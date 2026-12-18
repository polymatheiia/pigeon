package backup

import (
	"bytes"
	"os"
	"slices"
	"testing"

	"unifiedmessenger/engine/store"
	"unifiedmessenger/engine/store/storetest"
)

var (
	annaMsg = store.ChatRef{Network: store.NetworkMessenger, ChatID: "c1"}
	annaTG  = store.ChatRef{Network: "telegram", ChatID: "tg9"}
	bobMsg  = store.ChatRef{Network: store.NetworkMessenger, ChatID: "c2"}
)

// foldersSource is a store with two people, Anna on two networks and Bob, and three folders: Family
// (Anna by hand), Telegram (a rule, Anna left out of it, Bob taken in by hand) and an empty one.
func foldersSource(t *testing.T) *env {
	t.Helper()
	e := newEnv(t)
	foldersContent(t, e)
	e.run(nil)
	return e
}

func foldersContent(t *testing.T, e *env) {
	t.Helper()
	e.chat("c1", "Anna")
	e.chat("c2", "Bob")
	e.msg("m1", "c1", "hello", dec2026)
	anna, err := e.st.LinkChat(ctx, annaMsg.Network, annaMsg.ChatID, false)
	must(t, err)
	_, err = e.st.LinkChat(ctx, annaTG.Network, annaTG.ChatID, false)
	must(t, err)
	must(t, e.st.MergePersons(ctx, anna, mustPerson(t, e.st, annaTG.Network, annaTG.ChatID)))
	bob, err := e.st.LinkChat(ctx, bobMsg.Network, bobMsg.ChatID, false)
	must(t, err)
	family, err := e.st.CreateFolder(ctx, "Family", "heart", store.FolderRules{})
	must(t, err)
	telegram, err := e.st.CreateFolder(ctx, "Telegram", "plane", store.FolderRules{Networks: []string{"telegram"}, ExcludeMuted: true})
	must(t, err)
	_, err = e.st.CreateFolder(ctx, "Empty", "", store.FolderRules{})
	must(t, err)
	must(t, e.st.AddToFolder(ctx, family, anna))
	must(t, e.st.RemoveFromFolder(ctx, telegram, anna))
	must(t, e.st.AddToFolder(ctx, telegram, bob))
}

func (e *env) readApp() appPiece {
	e.t.Helper()
	r := &runner{folder: e.folder, keys: e.keys(), tmp: e.tmp, names: map[string]bool{}}
	for n := range e.files() {
		r.names[n] = true
	}
	var app appPiece
	found, err := r.getPiece("app", &app)
	must(e.t, err)
	if !found {
		e.t.Fatal("no app piece")
	}
	return app
}

// folderNames lists the folders of a store as "name icon" in order.
func folderState(t *testing.T, st *store.Store) (folders []store.Folder, members []store.FolderMember) {
	t.Helper()
	folders, err := st.Folders(ctx)
	must(t, err)
	members, err = st.FolderMembers(ctx)
	must(t, err)
	return
}

func TestFoldersAreInTheAppPieceAsChatsNeverPersonIDs(t *testing.T) {
	e := foldersSource(t)
	app := e.readApp()
	want := []pfolder{
		{Name: "Family", Icon: "heart", People: []pfolderPerson{{Chats: []pref{{"messenger", "c1"}, {"telegram", "tg9"}}}}},
		{Name: "Telegram", Icon: "plane", Rules: pfolderRules{Networks: []string{"telegram"}, ExcludeMuted: true},
			People: []pfolderPerson{{Chats: []pref{{"messenger", "c1"}, {"telegram", "tg9"}}, Excluded: true}, {Chats: []pref{{"messenger", "c2"}}}}},
		{Name: "Empty"},
	}
	if len(app.Folders) != 3 {
		t.Fatalf("%+v", app.Folders)
	}
	for i := range want {
		if !equalFolder(want[i], app.Folders[i]) {
			t.Errorf("folder %d: %+v, want %+v", i, app.Folders[i], want[i])
		}
	}
	// No person ID is written anywhere in the piece.
	raw := marshalPiece(app)
	if bytes.Contains(raw, []byte("person")) || bytes.Contains(raw, []byte("Person")) {
		t.Fatalf("a person is named in the piece: %s", raw)
	}
}

func equalFolder(a, b pfolder) bool {
	return a.Name == b.Name && a.Icon == b.Icon && slices.Equal(a.Rules.Networks, b.Rules.Networks) &&
		a.Rules.GroupsOnly == b.Rules.GroupsOnly && a.Rules.UnreadOnly == b.Rules.UnreadOnly &&
		a.Rules.Requests == b.Rules.Requests && a.Rules.ExcludeMuted == b.Rules.ExcludeMuted &&
		slices.EqualFunc(a.People, b.People, func(x, y pfolderPerson) bool {
			return x.Excluded == y.Excluded && slices.Equal(x.Chats, y.Chats)
		})
}

func TestTheSameFoldersComeBackOnAFreshStore(t *testing.T) {
	e := foldersSource(t)
	g := newTarget(t)
	// The people here get other IDs than where the backup was made.
	for _, c := range []string{"x1", "x2", "x3"} {
		_, err := g.st.LinkChat(ctx, "telegram", c, false)
		must(t, err)
	}
	res, err := g.restore(t, e, "correct horse", false)
	must(t, err)
	if res.Folders != 3 {
		t.Fatalf("%+v", res)
	}
	folders, members := folderState(t, g.st)
	var names []string
	for _, f := range folders {
		names = append(names, f.Name+"/"+f.Icon)
	}
	if !slices.Equal(names, []string{"Family/heart", "Telegram/plane", "Empty/"}) {
		t.Fatalf("%v", names)
	}
	if r := folders[1].Rules; !slices.Equal(r.Networks, []string{"telegram"}) || !r.ExcludeMuted || r.GroupsOnly || r.UnreadOnly || r.Requests {
		t.Fatalf("rules %+v", r)
	}
	anna, bob := mustPerson(t, g.st, annaMsg.Network, annaMsg.ChatID), mustPerson(t, g.st, bobMsg.Network, bobMsg.ChatID)
	if mustPerson(t, g.st, annaTG.Network, annaTG.ChatID) != anna {
		t.Fatal("link lost")
	}
	want := []store.FolderMember{{FolderID: folders[0].ID, PersonID: anna}, {FolderID: folders[1].ID, PersonID: anna, Excluded: true}, {FolderID: folders[1].ID, PersonID: bob}}
	slices.SortFunc(want, func(a, b store.FolderMember) int {
		if a.FolderID != b.FolderID {
			return int(a.FolderID - b.FolderID)
		}
		return int(a.PersonID - b.PersonID)
	})
	if !slices.Equal(members, want) {
		t.Fatalf("members %+v, want %+v", members, want)
	}
}

func TestASecondRestoreAddsNoFolders(t *testing.T) {
	e := foldersSource(t)
	g := newTarget(t)
	_, err := g.restore(t, e, "correct horse", false)
	must(t, err)
	res, err := g.restore(t, e, "correct horse", true)
	must(t, err)
	if res.Folders != 0 {
		t.Fatalf("%+v", res)
	}
	if n, m := storetest.Count(t, g.st, "um_folder"), storetest.Count(t, g.st, "um_folder_person"); n != 3 || m != 3 {
		t.Fatalf("%d folders, %d rows", n, m)
	}
}

func TestRestoreNeverRemovesOrChangesWhatTheOwnerHas(t *testing.T) {
	e := foldersSource(t)
	g := newTarget(t)
	must(t, g.st.UpsertChat(ctx, store.Chat{ID: "c1", Name: "Anna", Network: "messenger"}))
	anna, err := g.st.LinkChat(ctx, annaMsg.Network, annaMsg.ChatID, false)
	must(t, err)
	mine, err := g.st.CreateFolder(ctx, "Mine", "x", store.FolderRules{})
	must(t, err)
	family, err := g.st.CreateFolder(ctx, "family", "own", store.FolderRules{UnreadOnly: true})
	must(t, err)
	must(t, g.st.AddToFolder(ctx, mine, anna))
	res, err := g.restore(t, e, "correct horse", true)
	must(t, err)
	if res.Folders != 2 {
		t.Fatalf("%+v", res)
	}
	folders, members := folderState(t, g.st)
	var names []string
	for _, f := range folders {
		names = append(names, f.Name)
	}
	if !slices.Equal(names, []string{"Mine", "family", "Telegram", "Empty"}) {
		t.Fatalf("%v", names)
	}
	if folders[1].ID != family || folders[1].Icon != "own" || !folders[1].Rules.UnreadOnly {
		t.Fatalf("a folder with the name was changed: %+v", folders[1])
	}
	for _, m := range members {
		if m.FolderID == family {
			t.Fatalf("the backup's people were put in the owner's folder: %+v", members)
		}
	}
	// Anna's Telegram chat is a person of its own here (the restore does not join it to a person that exists), so
	// leaving Anna out of Telegram leaves both out, and Bob comes in.
	if len(members) != 4 || members[0] != (store.FolderMember{FolderID: mine, PersonID: anna}) {
		t.Fatalf("%+v", members)
	}
}

func TestABackupWrittenBeforeFoldersRestoresAndLeavesFoldersAlone(t *testing.T) {
	g := newTarget(t)
	folder, err := g.st.CreateFolder(ctx, "Mine", "", store.FolderRules{})
	must(t, err)
	res, err := Restore(ctx, g.st, DirFolder{Dir: fixtureDir}, fixturePass, g.media, g.tmp, "", true)
	must(t, err)
	if res.Folders != 0 || res.Chats != 3 {
		t.Fatalf("%+v", res)
	}
	folders, members := folderState(t, g.st)
	if len(folders) != 1 || folders[0].ID != folder || len(members) != 0 {
		t.Fatalf("%+v %+v", folders, members)
	}
	checkCompat(t, g.st)
}

func TestNoFoldersMeansNoFoldersKeyInThePiece(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "Anna")
	e.run(nil)
	if bytes.Contains(marshalPiece(e.readApp()), []byte("folders")) {
		t.Fatal("a store with no folders writes the same piece as before, so the digest does not change")
	}
}

func TestADeletedOrChangedFolderIsChangedInTheNextBackup(t *testing.T) {
	e := foldersSource(t)
	folders, _ := folderState(t, e.st)
	must(t, e.st.DeleteFolder(ctx, folders[0].ID))
	must(t, e.st.RenameFolder(ctx, folders[1].ID, "Plane", "jet"))
	res := e.run(nil)
	if res.Written != 1 {
		t.Fatalf("%+v", res)
	}
	app := e.readApp()
	if len(app.Folders) != 2 || app.Folders[0].Name != "Plane" || app.Folders[0].Icon != "jet" || app.Folders[1].Name != "Empty" {
		t.Fatalf("%+v", app.Folders)
	}
	if res = e.run(nil); res.Written != 0 {
		t.Fatalf("nothing changed, but %+v was written", res)
	}
}

func TestAStoreWithNothingYetLeavesTheBackupsFolders(t *testing.T) {
	e := foldersSource(t)
	// A new phone that has not restored: a store with no chat and no folder runs a backup into the same folder.
	fresh := newEnv(t)
	fresh.folder, fresh.master, fresh.dir = e.folder, e.master, e.dir
	fresh.run(nil)
	if n := len(fresh.readApp().Folders); n != 3 {
		t.Fatalf("the folders of the backup were wiped by an empty store: %d", n)
	}
}

func TestAStoreWithAFolderButNoChatsKeepsItsOwnFolder(t *testing.T) {
	e := foldersSource(t)
	fresh := newEnv(t)
	fresh.folder, fresh.master, fresh.dir = e.folder, e.master, e.dir
	_, err := fresh.st.CreateFolder(ctx, "Only", "", store.FolderRules{})
	must(t, err)
	fresh.run(nil)
	if app := fresh.readApp(); len(app.Folders) != 1 || app.Folders[0].Name != "Only" {
		t.Fatalf("%+v", app.Folders)
	}
}

// testdata/withfolders is a folder written by this build for foldersContent: the wire format of a folder
// is fixed from here on, as the old one is. Regenerate only on purpose (new random bytes, same content):
// UM_WRITE_FIXTURE=1 go test ./backup -run TestWriteFoldersFixture
const foldersFixtureDir = "testdata/withfolders"

// goldenFoldersAppDigest is the digest of the app piece of foldersContent.
const goldenFoldersAppDigest = "6c2bfb4127d7eff3b8fe6c8afce8443d2e3570f17f80ab1c2250c0a3f8c5c103"

func TestWriteFoldersFixture(t *testing.T) {
	if os.Getenv("UM_WRITE_FIXTURE") == "" {
		t.Skip("only to regenerate testdata/withfolders")
	}
	must(t, os.RemoveAll(foldersFixtureDir))
	must(t, os.MkdirAll(foldersFixtureDir, 0o755))
	e := newEnv(t)
	e.folder = DirFolder{Dir: foldersFixtureDir}
	master, err := setup(e.folder, fixturePass, e.tmp, fast)
	must(t, err)
	e.master = master
	foldersContent(t, e)
	e.run(nil)
}

func TestTheDigestOfAFolderPieceDoesNotChange(t *testing.T) {
	e := foldersSource(t)
	if got := stateDigests(t, e)["app"]; got != goldenFoldersAppDigest {
		t.Fatalf("the digest of the app piece with folders changed: %s", got)
	}
}

func TestRestoreFromABackupWrittenWithFolders(t *testing.T) {
	g := newTarget(t)
	res, err := Restore(ctx, g.st, DirFolder{Dir: foldersFixtureDir}, fixturePass, g.media, g.tmp, "", false)
	must(t, err)
	if res.Folders != 3 || res.Chats != 2 {
		t.Fatalf("%+v", res)
	}
	folders, members := folderState(t, g.st)
	if len(folders) != 3 || folders[0].Name != "Family" || folders[1].Rules.Networks[0] != "telegram" || len(members) != 3 {
		t.Fatalf("%+v %+v", folders, members)
	}
}

// groupsSource has a Messenger group and a Telegram group nobody has a person for, in two folders.
func groupsSource(t *testing.T) *env {
	t.Helper()
	e := foldersSource(t)
	must(t, e.st.UpsertChat(ctx, store.Chat{ID: "g1", Name: "Team", IsGroup: true, Network: "messenger", AccountID: "me"}))
	e.msg("mg", "g1", "group text", dec2026)
	folders, _ := folderState(t, e.st)
	tgGroup := store.ChatRef{Network: "telegram", ChatID: "-100"}
	must(t, e.st.AddChatToFolder(ctx, folders[0].ID, store.ChatRef{Network: store.NetworkMessenger, ChatID: "g1"}))
	must(t, e.st.AddChatToFolder(ctx, folders[0].ID, tgGroup))
	must(t, e.st.RemoveChatFromFolder(ctx, folders[1].ID, tgGroup))
	e.run(nil)
	return e
}

func TestGroupsInFoldersAreWrittenAsEntriesOfOneChat(t *testing.T) {
	e := groupsSource(t)
	app := e.readApp()
	got := app.Folders[0].People
	if len(got) != 3 || !slices.Equal(got[1].Chats, []pref{{"messenger", "g1"}}) || !slices.Equal(got[2].Chats, []pref{{"telegram", "-100"}}) {
		t.Fatalf("%+v", got)
	}
	if last := app.Folders[1].People; !last[len(last)-1].Excluded || !slices.Equal(last[len(last)-1].Chats, []pref{{"telegram", "-100"}}) {
		t.Fatalf("%+v", last)
	}
}

func TestGroupsInFoldersComeBackAndASecondRestoreAddsNothing(t *testing.T) {
	e := groupsSource(t)
	g := newTarget(t)
	res, err := g.restore(t, e, "correct horse", false)
	must(t, err)
	if res.Folders != 3 {
		t.Fatalf("%+v", res)
	}
	folders, _ := folderState(t, g.st)
	chats, err := g.st.FolderChatMembers(ctx)
	must(t, err)
	want := []store.FolderChatMember{
		{FolderID: folders[0].ID, Chat: store.ChatRef{Network: "messenger", ChatID: "g1"}},
		{FolderID: folders[0].ID, Chat: store.ChatRef{Network: "telegram", ChatID: "-100"}},
		{FolderID: folders[1].ID, Chat: store.ChatRef{Network: "telegram", ChatID: "-100"}, Excluded: true},
	}
	if !slices.Equal(chats, want) {
		t.Fatalf("%+v, want %+v", chats, want)
	}
	if _, err = g.restore(t, e, "correct horse", true); err != nil {
		t.Fatal(err)
	}
	if n := storetest.Count(t, g.st, "um_folder_chat"); n != 3 {
		t.Fatalf("%d chat rows after a second restore", n)
	}
}

func TestAFolderTheOwnerHasWithTheNameKeepsNoneOfTheBackupsGroups(t *testing.T) {
	e := groupsSource(t)
	g := newTarget(t)
	mine, err := g.st.CreateFolder(ctx, "FAMILY", "", store.FolderRules{})
	must(t, err)
	if _, err = g.restore(t, e, "correct horse", false); err != nil {
		t.Fatal(err)
	}
	chats, err := g.st.FolderChatMembers(ctx)
	must(t, err)
	for _, c := range chats {
		if c.FolderID == mine {
			t.Fatalf("a group was put in the owner's folder: %+v", chats)
		}
	}
}

func TestABackupWithFoldersButNoGroupsStillRestores(t *testing.T) {
	g := newTarget(t)
	res, err := Restore(ctx, g.st, DirFolder{Dir: foldersFixtureDir}, fixturePass, g.media, g.tmp, "", false)
	must(t, err)
	if res.Folders != 3 || storetest.Count(t, g.st, "um_folder_chat") != 0 {
		t.Fatalf("%+v", res)
	}
}
