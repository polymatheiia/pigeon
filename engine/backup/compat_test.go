package backup

import (
	"os"
	"path/filepath"
	"slices"
	"testing"

	"unifiedmessenger/engine/store"
	"unifiedmessenger/engine/store/storetest"
)

// The wire format and the digests are fixed: a backup written by any earlier
// build must restore, and a piece that did not change must not be written again.
// testdata/oldcode is a folder written by the build before the store took over
// the reading and writing of its tables; the digests below were taken from the
// same data by that build. Regenerate the folder (new random bytes, same
// content) only on purpose: UM_WRITE_FIXTURE=1 go test ./backup -run TestWriteFixture

const (
	fixturePass = "correct horse"
	fixtureDir  = "testdata/oldcode"
	// the media path is part of the digest, so the digest data uses a fixed one
	digestMediaPath = "/fixed/media/photo"
)

// compatSource is a store with one of everything a backup carries, and some of what it must leave out.
func compatSource(t *testing.T, e *env, mediaPath string) {
	t.Helper()
	e.chat("c1", "Anna")
	e.chat("c2", "Bob")
	must(t, e.st.UpsertChat(ctx, store.Chat{ID: "g1", Name: "Group", IsGroup: true, Network: "messenger", AccountID: "me"}))
	e.chat("req", "Stranger")
	must(t, e.st.SetRequest(ctx, "req", true))
	e.msg("m1", "c1", "the original", dec2026)
	e.msg("m2", "c1", "a reply", dec2026+1)
	must(t, e.st.SetReplyTo(ctx, "m2", "m1"))
	_, err := e.st.SetReaction(ctx, store.Reaction{EventID: "r1", MessageID: "m1", SenderID: "anna", SenderName: "Anna", Emoji: "👍", TimestampMS: dec2026 + 5})
	must(t, err)
	_, err = e.st.SetReaction(ctx, store.Reaction{EventID: "r2", MessageID: "m1", SenderID: "me", SenderName: "Me", Emoji: "❤", FromMe: true, TimestampMS: dec2026 + 6})
	must(t, err)
	e.msg("m3", "c1", "first draft", dec2026+2)
	must(t, e.st.EditMessageMarked(ctx, "m3", "second draft"))
	e.msg("m4", "c1", "SECRET-UNSENT-TEXT", dec2026+3)
	_, err = e.st.SetReaction(ctx, store.Reaction{EventID: "r3", MessageID: "m4", SenderID: "anna", SenderName: "Anna", Emoji: "😂", TimestampMS: dec2026 + 7})
	must(t, err)
	_, _, err = e.st.MarkUnsent(ctx, "m4")
	must(t, err)
	e.msg("m5", "c1", "january", jan2026)
	_, err = e.st.UpsertMessage(ctx, store.Message{ID: "m6", ChatID: "c1", Body: "mine", FromMe: true, Status: "sent", TimestampMS: dec2026 + 20})
	must(t, err)
	_, err = e.st.UpsertMessage(ctx, store.Message{ID: "m7", ChatID: "c1", Body: "not sent yet", FromMe: true, Status: "pending", TimestampMS: dec2026 + 30})
	must(t, err)
	_, err = e.st.UpsertMessage(ctx, store.Message{ID: "m8", ChatID: "c1", Body: "never went", FromMe: true, Status: "failed", TimestampMS: dec2026 + 31})
	must(t, err)
	e.msg("m9", "g1", "group text", dec2026)
	e.msg("m10", "req", "from a stranger", dec2026)
	_, err = e.st.UpsertMessage(ctx, store.Message{ID: "m11", ChatID: "c2", Status: "sent", TimestampMS: dec2026 + 9,
		Media: &store.Media{Kind: "photo", Name: "Pic.jpg", MIME: "image/jpeg", Size: 13, Path: mediaPath,
			MediaInfo: store.MediaInfo{Width: 640, Height: 480}}})
	must(t, err)

	anna, err := e.st.LinkChat(ctx, store.NetworkMessenger, "c1", false)
	must(t, err)
	tg, err := e.st.LinkChat(ctx, "telegram", "tg9", false)
	must(t, err)
	_ = tg
	must(t, e.st.MergePersons(ctx, anna, mustPerson(t, e.st, "telegram", "tg9")))
	must(t, e.st.SetPersonName(ctx, anna, "Ania"))
	must(t, e.st.SetPersonPicture(ctx, anna, store.ChatRef{Network: "telegram", ChatID: "tg9"}))
	must(t, e.st.Pin(ctx, store.ChatRef{Network: store.NetworkMessenger, ChatID: "c1"}, true))
	must(t, e.st.Snooze(ctx, store.ChatRef{Network: store.NetworkMessenger, ChatID: "c1"}, 9_000_000_000_000))
	// Non-Messenger chats outside c1's person: tg7 has no person, tg8 has one of its own.
	tg7, tg8 := store.ChatRef{Network: "telegram", ChatID: "tg7"}, store.ChatRef{Network: "telegram", ChatID: "tg8"}
	_, err = e.st.LinkChat(ctx, tg8.Network, tg8.ChatID, false)
	must(t, err)
	for _, c := range []store.ChatRef{tg7, tg8} {
		must(t, e.st.Pin(ctx, c, true))
		must(t, e.st.Snooze(ctx, c, 9_000_000_000_001))
	}
	must(t, e.st.AddScheduled(ctx, store.Scheduled{ID: "s1", Network: store.NetworkMessenger, ChatID: "c1", Body: "later text", SendAtMS: 9_100_000_000_000, CreatedMS: 5}))
	must(t, e.st.AddScheduled(ctx, store.Scheduled{ID: "s2", Network: store.NetworkMessenger, ChatID: "c1", Body: "mid-send", SendAtMS: 9_200_000_000_000, CreatedMS: 6}))
	claimed, err := e.st.ClaimScheduled(ctx, "s2")
	must(t, err)
	if !claimed {
		t.Fatal("not claimed")
	}
}

// "app" was taken again when the scheduled message lost its reply field: the source row had one
// ("m1") and has none now. A piece written for a row with none is the same bytes as before (the field was omitempty).
// goldenDigests are what the build that wrote testdata/oldcode recorded for compatSource.
var goldenDigests = map[string]string{
	"app":             "acdb99fa2ad1ad331f1b22cdb49d246f6e92243fb43b46c363e6ba5f7081aaf4",
	"chat/c1/2025-12": "e1334d0b3bc625f5d7196728385cbfc6dc23ee9f1d9ab41747e550b1e8b14887",
	"chat/c1/2026-01": "254245d2ab739890a3e32332abfbe8a5506e8c1aea8cf8f605d07343c1a73ddd",
	"chat/c2/2025-12": "9a35433ca659c00e4454f3861547ca77093232ea3ea29d7b416a86f68d85cbb0",
	"chat/g1/2025-12": "0da311f3a97e5ede5defaec410bab3d186d76f7ce42ea68e128c1b8d7ef83043",
}

func TestDigestsDoNotChange(t *testing.T) {
	e := newEnv(t)
	compatSource(t, e, digestMediaPath)
	e.run(map[string]string{"theme": "dark"})
	got := stateDigests(t, e)
	if len(got) != len(goldenDigests) {
		t.Fatalf("pieces %v", got)
	}
	for l, want := range goldenDigests {
		if got[l] != want {
			t.Errorf("digest of %s changed: %s, was %s", l, got[l], want)
		}
	}
}

func TestRestoreFromBackupWrittenByOldCode(t *testing.T) {
	g := newTarget(t)
	res, err := Restore(ctx, g.st, DirFolder{Dir: fixtureDir}, fixturePass, g.media, g.tmp, "", false)
	must(t, err)
	// c1, c2, g1; the request chat was never written
	if res.Chats != 3 || res.Messages != 8 || res.Files != 1 || len(res.Missing)+len(res.Damaged) != 0 || res.Extra["theme"] != "dark" {
		t.Fatalf("%+v", res)
	}
	if _, found, _ := g.st.Chat(ctx, "req"); found {
		t.Fatal("a message request came back")
	}
	checkCompat(t, g.st)

	// The second restore adds nothing.
	res, err = Restore(ctx, g.st, DirFolder{Dir: fixtureDir}, fixturePass, g.media, g.tmp, "", true)
	must(t, err)
	if res.Chats+res.Messages+res.Files != 0 {
		t.Fatalf("second restore %+v", res)
	}
	checkCompat(t, g.st)
}

func checkCompat(t *testing.T, st *store.Store) {
	t.Helper()
	msgs, err := st.Messages(ctx, "c1", 1<<60, "", 50)
	must(t, err)
	msgs, err = st.Annotate(ctx, msgs)
	must(t, err)
	by := map[string]store.Message{}
	for _, m := range msgs {
		by[m.ID] = m
	}
	for _, gone := range []string{"m7", "m8"} {
		if _, ok := by[gone]; ok {
			t.Errorf("%s was never sent and must not be restored", gone)
		}
	}
	if len(msgs) != 6 {
		t.Fatalf("%d messages in c1", len(msgs))
	}
	if q := by["m2"].ReplyTo; q == nil || q.MessageID != "m1" {
		t.Fatalf("quote %+v", by["m2"].ReplyTo)
	}
	if len(by["m1"].Reactions) != 2 {
		t.Fatalf("reactions %+v", by["m1"].Reactions)
	}
	if !by["m3"].Edited || by["m3"].Body != "second draft" {
		t.Fatalf("edit %+v", by["m3"])
	}
	if !by["m4"].Unsent || by["m4"].Body != "" || len(by["m4"].Reactions) != 0 {
		t.Fatalf("unsent %+v", by["m4"])
	}
	if by["m6"].Status != "sent" || !by["m6"].FromMe || by["m1"].Status != "" {
		t.Fatalf("status %q %q", by["m6"].Status, by["m1"].Status)
	}
	chat, _, _ := st.Chat(ctx, "c1")
	if chat.Preview != "january" || chat.LastActivityMS != jan2026 {
		t.Fatalf("chat %+v", chat)
	}
	photo, found, err := st.Message(ctx, "m11")
	must(t, err)
	if !found || photo.Media == nil || photo.Media.Name != "Pic.jpg" || photo.Media.Width != 640 || photo.Media.Height != 480 {
		t.Fatalf("photo %+v", photo)
	}
	if b, err := os.ReadFile(photo.Media.Path); err != nil || string(b) != "PHOTO-CONTENT" {
		t.Fatalf("file %q %v", b, err)
	}
	if hits, err := st.Search(ctx, "pic.jpg", 10); err != nil || len(hits) == 0 {
		t.Fatalf("restored file name is not searchable: %v %v", hits, err)
	}
	p := mustPerson(t, st, store.NetworkMessenger, "c1")
	if mustPerson(t, st, "telegram", "tg9") != p {
		t.Fatal("link lost")
	}
	profiles, err := st.PersonProfiles(ctx)
	must(t, err)
	if pr := profiles[p]; pr.Name != "Ania" || pr.Picture != (store.ChatRef{Network: "telegram", ChatID: "tg9"}) {
		t.Fatalf("profile %+v", pr)
	}
	org, err := st.Organise(ctx)
	must(t, err)
	// c1 and tg9 are one person, tg8 a person of its own, tg7 has none.
	if len(org.Pinned) != 4 || len(org.Snoozed) != 4 {
		t.Fatalf("organise %+v", org)
	}
	for _, c := range []store.ChatRef{{Network: store.NetworkMessenger, ChatID: "c1"}, {Network: "telegram", ChatID: "tg9"},
		{Network: "telegram", ChatID: "tg8"}, {Network: "telegram", ChatID: "tg7"}} {
		if !slices.Contains(org.Pinned, c) {
			t.Errorf("%v is not pinned: %+v", c, org.Pinned)
		}
		if !slices.ContainsFunc(org.Snoozed, func(n store.Snooze) bool {
			return n.Network == c.Network && n.ChatID == c.ChatID && n.UntilMS >= 9_000_000_000_000
		}) {
			t.Errorf("%v is not snoozed: %+v", c, org.Snoozed)
		}
	}
	// The old backup holds a row for each chat; the store keeps one for a person, and one for a chat with none.
	for table, want := range map[string]int{"um_pin_person": 2, "um_snooze_person": 2, "um_pin": 1, "um_snooze": 1} {
		if n := storetest.Count(t, st, table); n != want {
			t.Errorf("%s has %d, want %d", table, n, want)
		}
	}
	list, err := st.ScheduledMessages(ctx)
	must(t, err)
	if len(list) != 2 || list[0].ID != "s1" || list[1].State != store.StateUnknown {
		t.Fatalf("scheduled %+v", list)
	}
}

func TestWriteFixture(t *testing.T) {
	if os.Getenv("UM_WRITE_FIXTURE") == "" {
		t.Skip("only to regenerate testdata/oldcode")
	}
	must(t, os.RemoveAll(fixtureDir))
	must(t, os.MkdirAll(fixtureDir, 0o755))
	e := newEnv(t)
	e.folder = DirFolder{Dir: fixtureDir}
	master, err := setup(e.folder, fixturePass, e.tmp, fast)
	must(t, err)
	e.master = master
	path := filepath.Join(e.media, "photo")
	must(t, os.WriteFile(path, []byte("PHOTO-CONTENT"), 0o600))
	compatSource(t, e, path)
	e.run(map[string]string{"theme": "dark"})
}

// TestPrintDigests prints the digests to put in goldenDigests.
func TestPrintDigests(t *testing.T) {
	if os.Getenv("UM_PRINT_DIGESTS") == "" {
		t.Skip()
	}
	e := newEnv(t)
	compatSource(t, e, digestMediaPath)
	e.run(map[string]string{"theme": "dark"})
	for l, d := range stateDigests(t, e) {
		t.Logf("%q: %q,", l, d)
	}
}

func stateDigests(t *testing.T, e *env) map[string]string {
	t.Helper()
	raw, err := getBytes(e.folder, HeaderName, e.tmp)
	must(t, err)
	h, _, err := OpenHeaderWithMaster(raw, e.master)
	must(t, err)
	out, err := e.st.BackupState(ctx, h.FolderID)
	must(t, err)
	return out
}
