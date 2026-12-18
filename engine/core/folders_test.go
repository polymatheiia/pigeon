package core

import (
	"testing"

	"github.com/stretchr/testify/require"

	"unifiedmessenger/engine/localmatrix"
	"unifiedmessenger/engine/store"
)

// folderWorld is a registry that three networks told of: people with unread, muted,
// snoozed, archived and request chats, and a group.
//
//	telegram t1  Anna    unread
//	whatsapp1 w1 Anna    (same person, read)
//	instagram i1 Bob     unread, muted
//	telegram t2  Cy      unread, snoozed
//	telegram t3  Dee     unread, archived (no row at all)
//	telegram -1  Team    group, unread
//	instagram i2 Eve     unread, a message request
//	whatsapp1 w2 Fay     read
type folderWorld struct {
	r                            *Registry
	st                           *store.Store
	anna, bob, cy, dee, eve, fay int64
}

func newFolderWorld(t *testing.T) folderWorld {
	t.Helper()
	r, st := registryOnly(t)
	told(t, r, "telegram",
		Member{ChatID: "t1", Name: "Anna", Unread: true, LastActivityMS: 80},
		Member{ChatID: "t2", Name: "Cy", Unread: true, LastActivityMS: 60},
		Member{ChatID: "t3", Name: "Dee", Unread: true, Archived: true, LastActivityMS: 50},
		Member{ChatID: "-1", Name: "Team", IsGroup: true, Unread: true, LastActivityMS: 40})
	told(t, r, "whatsapp1",
		Member{ChatID: "w1", Name: "Ania", LastActivityMS: 70},
		Member{ChatID: "w2", Name: "Fay", LastActivityMS: 20})
	told(t, r, "instagram",
		Member{ChatID: "i1", Name: "Bob", Unread: true, Muted: true, LastActivityMS: 30},
		Member{ChatID: "i2", Name: "Eve", Unread: true, Request: true, LastActivityMS: 10})
	person := func(network, chat string) int64 {
		id, found, err := st.Person(ctx, network, chat)
		require.NoError(t, err)
		require.True(t, found)
		return id
	}
	anna := person("telegram", "t1")
	require.NoError(t, st.MergePersons(ctx, anna, person("whatsapp1", "w1")))
	w := folderWorld{r: r, st: st, anna: anna, bob: person("instagram", "i1"), cy: person("telegram", "t2"),
		dee: person("telegram", "t3"), eve: person("instagram", "i2"), fay: person("whatsapp1", "w2")}
	require.NoError(t, st.Snooze(ctx, store.ChatRef{Network: "telegram", ChatID: "t2"}, 9_000_000_000_000))
	return w
}

func (w folderWorld) folder(t *testing.T, name string, rules store.FolderRules, hand ...int64) int64 {
	t.Helper()
	id, err := w.st.CreateFolder(ctx, name, "", rules)
	require.NoError(t, err)
	for _, p := range hand {
		require.NoError(t, w.st.AddToFolder(ctx, id, p))
	}
	return id
}

func (w folderWorld) names(t *testing.T, folder int64) (out []string) {
	t.Helper()
	rows, err := w.r.FolderPeople(ctx, folder)
	require.NoError(t, err)
	for _, row := range rows {
		out = append(out, row.Name)
	}
	return
}

func (w folderWorld) info(t *testing.T, folder int64) FolderInfo {
	t.Helper()
	all, err := w.r.Folders(ctx)
	require.NoError(t, err)
	for _, f := range all {
		if f.ID == folder {
			return f
		}
	}
	t.Fatalf("no folder %d", folder)
	return FolderInfo{}
}

func TestAFolderOfPeopleChosenByHandListsThemInInboxOrder(t *testing.T) {
	w := newFolderWorld(t)
	f := w.folder(t, "Close", store.FolderRules{}, w.fay, w.bob, w.anna)
	require.Equal(t, []string{"Anna", "Bob", "Fay"}, w.names(t, f), "newest first, as in the inbox")
	require.NoError(t, w.st.Pin(ctx, store.ChatRef{Network: "whatsapp1", ChatID: "w2"}, true))
	require.Equal(t, []string{"Fay", "Anna", "Bob"}, w.names(t, f), "and pinned first, as in the inbox")
	row, err := w.r.FolderPeople(ctx, f)
	require.NoError(t, err)
	require.Len(t, row[1].Members, 2, "Anna's row carries both her networks")
}

func TestAPersonWithManyChatsIsInAFolderOnce(t *testing.T) {
	w := newFolderWorld(t)
	f := w.folder(t, "Anna", store.FolderRules{Networks: []string{"telegram", "whatsapp1"}}, w.anna)
	require.Equal(t, 1, countOf(w.names(t, f), "Anna"))
	require.Equal(t, 1, w.info(t, w.folder(t, "Only Anna", store.FolderRules{}, w.anna)).People)
}

func countOf(list []string, s string) (n int) {
	for _, x := range list {
		if x == s {
			n++
		}
	}
	return
}

func TestUnreadCountsLeaveOutSnoozedArchivedAndRequests(t *testing.T) {
	w := newFolderWorld(t)
	f := w.folder(t, "Everyone", store.FolderRules{}, w.anna, w.bob, w.cy, w.dee, w.eve, w.fay)
	got := w.info(t, f)
	require.Equal(t, []string{"Anna", "Cy", "Bob", "Fay"}, w.names(t, f), "Dee is archived, Eve is a request")
	require.Equal(t, 4, got.People)
	require.Equal(t, 1, got.Unread, "Anna: Cy is snoozed, Dee archived, Eve a request, Bob muted")
	require.Equal(t, 1, got.MutedUnread, "Bob")
}

func TestAWokenSnoozeCountsAgain(t *testing.T) {
	w := newFolderWorld(t)
	f := w.folder(t, "Cy", store.FolderRules{}, w.cy)
	require.Zero(t, w.info(t, f).Unread)
	_, err := w.st.WakeDue(ctx, 9_000_000_000_001)
	require.NoError(t, err)
	require.Equal(t, 1, w.info(t, f).Unread, "the snooze ended: the chat is back in the list")
}

func TestUnreadCountOfAPersonWithTwoUnreadChatsIsOne(t *testing.T) {
	w := newFolderWorld(t)
	told(t, w.r, "whatsapp1", Member{ChatID: "w1", Name: "Ania", Unread: true, LastActivityMS: 70}, Member{ChatID: "w2", Name: "Fay", LastActivityMS: 20})
	require.Equal(t, 1, w.info(t, w.folder(t, "A", store.FolderRules{}, w.anna)).Unread)
}

func TestAGroupHasNoPersonSoOnlyRulesTakeItIn(t *testing.T) {
	w := newFolderWorld(t)
	f := w.folder(t, "Groups", store.FolderRules{GroupsOnly: true})
	require.Equal(t, []string{"Team"}, w.names(t, f))
	require.Equal(t, 1, w.info(t, f).Unread)
}

func TestARuleByNetworkTakesInAPersonWithAChatThere(t *testing.T) {
	w := newFolderWorld(t)
	f := w.folder(t, "Telegram", store.FolderRules{Networks: []string{"telegram"}})
	require.Equal(t, []string{"Anna", "Cy", "Team"}, w.names(t, f), "Dee's only chat is archived, so Dee has no row")
	both := w.folder(t, "WhatsApp or Instagram", store.FolderRules{Networks: []string{"whatsapp1", "instagram"}})
	require.Equal(t, []string{"Anna", "Bob", "Fay"}, w.names(t, both))
}

func TestRulesThatAreSetAllHold(t *testing.T) {
	w := newFolderWorld(t)
	f := w.folder(t, "Unread on Telegram", store.FolderRules{Networks: []string{"telegram"}, UnreadOnly: true})
	require.Equal(t, []string{"Anna", "Cy", "Team"}, w.names(t, f))
	g := w.folder(t, "Unread WhatsApp", store.FolderRules{Networks: []string{"whatsapp1"}, UnreadOnly: true})
	require.Equal(t, []string{"Anna"}, w.names(t, g), "Fay is read; Anna's other chat is unread")
	h := w.folder(t, "Unread groups", store.FolderRules{GroupsOnly: true, UnreadOnly: true, Networks: []string{"instagram"}})
	require.Empty(t, w.names(t, h), "the group is not on Instagram")
}

func TestMessageRequestsAreInNoFolderUnlessTheFolderAsksForThem(t *testing.T) {
	w := newFolderWorld(t)
	by := w.folder(t, "Hand", store.FolderRules{}, w.eve)
	require.Empty(t, w.names(t, by), "a request is not in the list yet")
	asks := w.folder(t, "Requests", store.FolderRules{Requests: true})
	require.Equal(t, []string{"Eve"}, w.names(t, asks), "only requests")
	require.Zero(t, w.info(t, asks).Unread, "a request does not count as unread")
}

func TestExcludeMutedLeavesThemOutHoweverTheyCame(t *testing.T) {
	w := newFolderWorld(t)
	f := w.folder(t, "No muted", store.FolderRules{Networks: []string{"instagram", "telegram"}, ExcludeMuted: true}, w.bob)
	require.Equal(t, []string{"Anna", "Cy", "Team"}, w.names(t, f), "Bob was added by hand and is muted")
	g := w.folder(t, "Muted ok", store.FolderRules{ExcludeMuted: false}, w.bob)
	require.Equal(t, []string{"Bob"}, w.names(t, g))
	h := w.folder(t, "Only the flag", store.FolderRules{ExcludeMuted: true})
	require.Empty(t, w.names(t, h), "the flag alone takes nobody in")
}

func TestAnExcludedPersonStaysOutOfARuleFolderAndComesBackByHand(t *testing.T) {
	w := newFolderWorld(t)
	f := w.folder(t, "Telegram", store.FolderRules{Networks: []string{"telegram"}})
	require.NoError(t, w.st.RemoveFromFolder(ctx, f, w.cy))
	require.Equal(t, []string{"Anna", "Team"}, w.names(t, f))
	require.NoError(t, w.st.AddToFolder(ctx, f, w.cy))
	require.Equal(t, []string{"Anna", "Cy", "Team"}, w.names(t, f))
}

func TestPeopleWhoChangeNetworkMoveInAndOutOfRuleFoldersButNotOutOfHandPicked(t *testing.T) {
	w := newFolderWorld(t)
	rule := w.folder(t, "WhatsApp", store.FolderRules{Networks: []string{"whatsapp1"}})
	hand := w.folder(t, "Hand", store.FolderRules{Networks: []string{"whatsapp1"}}, w.cy)
	excluded := w.folder(t, "Kept out", store.FolderRules{Networks: []string{"whatsapp1"}})
	require.NoError(t, w.st.RemoveFromFolder(ctx, excluded, w.cy))
	require.Equal(t, []string{"Anna", "Fay"}, w.names(t, rule))

	// Cy gets a WhatsApp chat of their own and the owner links it.
	told(t, w.r, "whatsapp1", Member{ChatID: "w1", Name: "Ania", LastActivityMS: 70}, Member{ChatID: "w2", Name: "Fay", LastActivityMS: 20},
		Member{ChatID: "w3", Name: "Cy", LastActivityMS: 90})
	require.NoError(t, w.st.MergePersons(ctx, w.cy, personOfChat(t, w.st, "whatsapp1", "w3")))
	require.Equal(t, []string{"Cy", "Anna", "Fay"}, w.names(t, rule), "Cy joined the rule folder")
	require.NotContains(t, w.names(t, excluded), "Cy", "the exclusion follows the person")

	// Cy's Telegram chat goes: they are on WhatsApp only. Then it all goes: no chat, no person.
	require.NoError(t, w.st.UnlinkChat(ctx, "telegram", "t2"))
	told(t, w.r, "telegram", Member{ChatID: "t1", Name: "Anna", Unread: true, LastActivityMS: 80})
	require.Contains(t, w.names(t, rule), "Cy")
	require.NoError(t, w.st.UnlinkChat(ctx, "whatsapp1", "w3"))
	told(t, w.r, "whatsapp1", Member{ChatID: "w1", Name: "Ania", LastActivityMS: 70}, Member{ChatID: "w2", Name: "Fay", LastActivityMS: 20})
	require.NotContains(t, w.names(t, rule), "Cy")
	require.NotContains(t, w.names(t, hand), "Cy", "a person with no chat is in no folder")
	rows, err := w.st.FolderMembers(ctx)
	require.NoError(t, err)
	for _, m := range rows {
		require.NotEqual(t, w.cy, m.PersonID, "the rows went with the person")
	}
}

func personOfChat(t *testing.T, st *store.Store, network, chat string) int64 {
	t.Helper()
	id, found, err := st.Person(ctx, network, chat)
	require.NoError(t, err)
	require.True(t, found)
	return id
}

func TestFoldersAreListedInOrderWithTheirCounts(t *testing.T) {
	w := newFolderWorld(t)
	a := w.folder(t, "A", store.FolderRules{}, w.anna)
	b := w.folder(t, "B", store.FolderRules{GroupsOnly: true})
	require.NoError(t, w.st.MoveFolder(ctx, b, -1))
	all, err := w.r.Folders(ctx)
	require.NoError(t, err)
	require.Len(t, all, 2)
	require.Equal(t, b, all[0].ID)
	require.Equal(t, a, all[1].ID)
	require.Equal(t, FolderInfo{ID: a, Name: "A", Position: 1, People: 1, Unread: 1}, all[1])
	require.Equal(t, store.FolderRules{GroupsOnly: true}, all[0].Rules)
}

func TestFolderPeopleOfAMissingFolderIsAnError(t *testing.T) {
	w := newFolderWorld(t)
	_, err := w.r.FolderPeople(ctx, 99)
	require.ErrorIs(t, err, store.ErrNoFolder)
}

func TestNoFoldersIsAnEmptyListNotAnError(t *testing.T) {
	r, _ := registryOnly(t)
	all, err := r.Folders(ctx)
	require.NoError(t, err)
	require.Empty(t, all)
}

func TestTheEngineAnnouncesFolderChangesAndTakesPeopleByID(t *testing.T) {
	e, _, _, _, s := loggedInClock(t)
	id, err := e.CreateFolder(ctx, "Work", "briefcase", store.FolderRules{})
	require.NoError(t, err)
	require.True(t, s.has(localmatrix.Event{Type: "organise"}), "the list redraws")
	require.NoError(t, e.Registry().NetworkChanged(ctx, "telegram", []Member{{ChatID: "t1", Name: "Anna", LastActivityMS: 5}}))
	p, err := e.PersonOf(ctx, store.ChatRef{Network: "telegram", ChatID: "t1"})
	require.NoError(t, err)
	require.NotZero(t, p)
	require.NoError(t, e.AddToFolder(ctx, id, p))
	rows, err := e.FolderPeople(ctx, id)
	require.NoError(t, err)
	require.Len(t, rows, 1)
	require.NoError(t, e.RenameFolder(ctx, id, "Office", "star"))
	require.NoError(t, e.SetFolderRules(ctx, id, store.FolderRules{UnreadOnly: true}))
	other, err := e.CreateFolder(ctx, "Home", "", store.FolderRules{})
	require.NoError(t, err)
	require.NoError(t, e.MoveFolder(ctx, other, -1))
	all, err := e.Folders(ctx)
	require.NoError(t, err)
	require.Equal(t, "Home", all[0].Name)
	require.Equal(t, "Office", all[1].Name)
	require.NoError(t, e.RemoveFromFolder(ctx, id, p))
	require.NoError(t, e.DeleteFolder(ctx, id))
	all, err = e.Folders(ctx)
	require.NoError(t, err)
	require.Len(t, all, 1)
	require.ErrorIs(t, e.AddToFolder(ctx, other, 0), store.ErrNoPerson, "a group has no person")
}

func TestAnArchivedChatDoesNotPutAPersonInAFolderByNetwork(t *testing.T) {
	w := newFolderWorld(t)
	told(t, w.r, "instagram",
		Member{ChatID: "i1", Name: "Bob", Unread: true, Muted: true, LastActivityMS: 30},
		Member{ChatID: "i2", Name: "Eve", Unread: true, Request: true, LastActivityMS: 10},
		Member{ChatID: "i3", Name: "Cy", Archived: true, LastActivityMS: 5})
	require.NoError(t, w.st.MergePersons(ctx, w.cy, personOfChat(t, w.st, "instagram", "i3")))
	f := w.folder(t, "Instagram", store.FolderRules{Networks: []string{"instagram"}})
	require.Equal(t, []string{"Bob"}, w.names(t, f), "Cy's Instagram chat is archived: the inbox does not show it")
}

var teamChat = store.ChatRef{Network: "telegram", ChatID: "-1"}

func TestAGroupAddedByHandIsListedAndCountedLikeAPerson(t *testing.T) {
	w := newFolderWorld(t)
	f := w.folder(t, "Family", store.FolderRules{}, w.anna)
	require.NoError(t, w.st.AddChatToFolder(ctx, f, teamChat))
	require.Equal(t, []string{"Anna", "Team"}, w.names(t, f))
	got := w.info(t, f)
	require.Equal(t, 2, got.People)
	require.Equal(t, 2, got.Unread, "Anna and the group")
	require.NoError(t, w.st.Snooze(ctx, teamChat, 9_000_000_000_000))
	got = w.info(t, f)
	require.Equal(t, 2, got.People, "a snoozed group stays in the list")
	require.Equal(t, 1, got.Unread, "and does not count")
	require.NoError(t, w.st.RemoveChatFromFolder(ctx, f, teamChat))
	require.Equal(t, []string{"Anna"}, w.names(t, f))
}

func TestAMutedOrRequestGroupFollowsTheSameRulesAsAPerson(t *testing.T) {
	w := newFolderWorld(t)
	told(t, w.r, "telegram",
		Member{ChatID: "-1", Name: "Team", IsGroup: true, Unread: true, Muted: true, LastActivityMS: 40},
		Member{ChatID: "-2", Name: "Club", IsGroup: true, Unread: true, Request: true, LastActivityMS: 41},
		Member{ChatID: "-3", Name: "Old", IsGroup: true, Unread: true, Archived: true, LastActivityMS: 42})
	f := w.folder(t, "G", store.FolderRules{})
	for _, id := range []string{"-1", "-2", "-3"} {
		require.NoError(t, w.st.AddChatToFolder(ctx, f, store.ChatRef{Network: "telegram", ChatID: id}))
	}
	require.Equal(t, []string{"Team"}, w.names(t, f), "a request and an archived chat are not in the list")
	require.Equal(t, 1, w.info(t, f).MutedUnread)
	require.Zero(t, w.info(t, f).Unread)
	q := w.folder(t, "Quiet", store.FolderRules{ExcludeMuted: true})
	require.NoError(t, w.st.AddChatToFolder(ctx, q, teamChat))
	require.Empty(t, w.names(t, q))
}

func TestAGroupCanBeLeftOutOfARuleFolder(t *testing.T) {
	w := newFolderWorld(t)
	f := w.folder(t, "Groups", store.FolderRules{GroupsOnly: true})
	require.Equal(t, []string{"Team"}, w.names(t, f))
	require.NoError(t, w.st.RemoveChatFromFolder(ctx, f, teamChat))
	require.Empty(t, w.names(t, f))
	require.NoError(t, w.st.AddChatToFolder(ctx, f, teamChat))
	require.Equal(t, []string{"Team"}, w.names(t, f))
}

func TestAChatThatIsLinkedLaterKeepsItsFolder(t *testing.T) {
	w := newFolderWorld(t)
	// The owner takes Fay's chat off her person: a row with no person that is not a group.
	require.NoError(t, w.st.UnlinkChat(ctx, "whatsapp1", "w2"))
	f := w.folder(t, "F", store.FolderRules{})
	require.NoError(t, w.st.AddChatToFolder(ctx, f, store.ChatRef{Network: "whatsapp1", ChatID: "w2"}))
	require.Equal(t, []string{"Fay"}, w.names(t, f))
	p, err := w.st.LinkChat(ctx, "whatsapp1", "w2", false)
	require.NoError(t, err)
	require.Equal(t, []string{"Fay"}, w.names(t, f), "still in it, now as a person")
	ms, err := w.st.FolderMembers(ctx)
	require.NoError(t, err)
	require.Equal(t, []store.FolderMember{{FolderID: f, PersonID: p}}, ms)
}

func TestTheEngineAddsAGroupByChat(t *testing.T) {
	e, _, _, _, _ := loggedInClock(t)
	require.NoError(t, e.Registry().NetworkChanged(ctx, "telegram", []Member{{ChatID: "-1", Name: "Team", IsGroup: true, LastActivityMS: 5}}))
	f, err := e.CreateFolder(ctx, "Family", "", store.FolderRules{})
	require.NoError(t, err)
	require.NoError(t, e.AddChatToFolder(ctx, f, store.ChatRef{Network: "telegram", ChatID: "-1"}))
	rows, err := e.FolderPeople(ctx, f)
	require.NoError(t, err)
	require.Len(t, rows, 1)
	require.NoError(t, e.RemoveChatFromFolder(ctx, f, store.ChatRef{Network: "telegram", ChatID: "-1"}))
	rows, err = e.FolderPeople(ctx, f)
	require.NoError(t, err)
	require.Empty(t, rows)
	require.ErrorIs(t, e.AddChatToFolder(ctx, 99, store.ChatRef{Network: "telegram", ChatID: "-1"}), store.ErrNoFolder)
}

func TestTheEngineRefusesAFolderNamedAll(t *testing.T) {
	e, _, _, _, _ := loggedInClock(t)
	_, err := e.CreateFolder(ctx, " ALL ", "", store.FolderRules{})
	require.ErrorIs(t, err, store.ErrFolderReserved)
	id, err := e.CreateFolder(ctx, "Work", "", store.FolderRules{})
	require.NoError(t, err)
	require.ErrorIs(t, e.RenameFolder(ctx, id, "all", ""), store.ErrFolderReserved)
}
