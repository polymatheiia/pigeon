package backup

import (
	"bytes"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"pigeon/engine/store"
	"pigeon/engine/store/storetest"
)

// source makes a backup of a small store and returns the env that made it.
func source(t *testing.T) *env {
	e := newEnv(t)
	e.chat("c1", "Anna")
	e.chat("g1", "Group")
	must(t, e.st.UpsertChat(ctx, store.Chat{ID: "g1", Name: "Group", IsGroup: true, Network: "messenger", AccountID: "me"}))
	e.msg("m1", "c1", "hello from December", dec2026)
	e.msg("m2", "c1", "hello from January", jan2026)
	e.file("m3", "c1", "PHOTO-CONTENT", dec2026+9)
	e.msg("m4", "g1", "group text", dec2026)
	_, err := e.st.UpsertMessage(ctx, store.Message{ID: "m5", ChatID: "c1", Body: "mine", FromMe: true, Status: "sent", TimestampMS: dec2026 + 20})
	must(t, err)
	_, err = e.st.LinkChat(ctx, "telegram", "tg9", false)
	must(t, err)
	// the owner put the telegram chat and Anna on one person
	must(t, e.st.MergePersons(ctx, mustPerson(t, e.st, store.NetworkMessenger, "c1"), mustPerson(t, e.st, "telegram", "tg9")))
	e.run(map[string]string{"pins": `["c1"]`})
	return e
}

type target struct {
	st    *store.Store
	media string
	tmp   string
}

func newTarget(t *testing.T) target {
	return target{st: newStore(t), media: t.TempDir(), tmp: t.TempDir()}
}

func (g target) restore(t *testing.T, e *env, pass string, confirm bool) (Restored, error) {
	return Restore(ctx, g.st, e.folder, pass, g.media, g.tmp, "", confirm)
}

func TestRestoreOnWipedStore(t *testing.T) {
	e := source(t)
	g := newTarget(t)
	res, err := g.restore(t, e, "correct horse", false)
	must(t, err)
	if res.Chats != 2 || res.Messages != 5 || res.Files != 1 || len(res.Missing)+len(res.Damaged) != 0 {
		t.Fatalf("%+v", res)
	}
	if res.Extra["pins"] != `["c1"]` {
		t.Fatalf("extra %v", res.Extra)
	}
	msgs, err := g.st.Messages(ctx, "c1", 1<<60, "", 50)
	must(t, err)
	if len(msgs) != 4 || msgs[0].Body != "hello from December" || msgs[2].Body != "mine" || msgs[2].Status != "sent" || msgs[3].Body != "hello from January" {
		t.Fatalf("%+v", msgs)
	}
	var photo store.Message
	for _, m := range msgs {
		if m.ID == "m3" {
			photo = m
		}
	}
	got, err := g.st.Files().ReadFile(photo.Media.Path)
	if err != nil || string(got) != "PHOTO-CONTENT" || photo.Media.Name != "pic.jpg" || photo.Media.Size != 13 {
		t.Fatalf("photo %+v %v", photo.Media, err)
	}
	chat, found, _ := g.st.Chat(ctx, "c1")
	if !found || chat.Name != "Anna" || chat.Preview != "hello from January" || chat.LastActivityMS != jan2026 {
		t.Fatalf("%+v", chat)
	}
	p1, f1, _ := g.st.Person(ctx, store.NetworkMessenger, "c1")
	p2, f2, _ := g.st.Person(ctx, "telegram", "tg9")
	if !f1 || !f2 || p1 != p2 {
		t.Fatalf("links %v %v %v %v", p1, f1, p2, f2)
	}
	if _, found, _ := g.st.Person(ctx, store.NetworkMessenger, "g1"); found {
		t.Fatal("a group has a person")
	}
}

func TestSecondRestoreAddsNothing(t *testing.T) {
	e := source(t)
	g := newTarget(t)
	_, err := g.restore(t, e, "correct horse", false)
	must(t, err)
	res, err := g.restore(t, e, "correct horse", true)
	must(t, err)
	if res.Chats+res.Messages+res.Files != 0 {
		t.Fatalf("%+v", res)
	}
	if persons := storetest.Count(t, g.st, "um_person"); persons != 1 {
		t.Fatalf("%d persons", persons)
	}
}

func TestRestoreNeedsConfirmAndKeepsLiveData(t *testing.T) {
	e := source(t)
	g := newTarget(t)
	must(t, g.st.UpsertChat(ctx, store.Chat{ID: "c1", Name: "Live Anna"}))
	addMsg(t, g.st, "m1", "c1", "live edit", dec2026)
	_, err := g.restore(t, e, "correct horse", false)
	if !errors.Is(err, ErrNeedsConfirm) {
		t.Fatalf("err %v", err)
	}
	if m, _, _ := g.st.Message(ctx, "m2"); m.ID != "" {
		t.Fatal("the unconfirmed restore wrote")
	}
	_, err = g.restore(t, e, "correct horse", true)
	must(t, err)
	m, _, _ := g.st.Message(ctx, "m1")
	chat, _, _ := g.st.Chat(ctx, "c1")
	if m.Body != "live edit" || chat.Name != "Live Anna" {
		t.Fatalf("live data overwritten: %q %q", m.Body, chat.Name)
	}
	if m2, _, _ := g.st.Message(ctx, "m2"); m2.Body != "hello from January" {
		t.Fatal("the rest was not restored")
	}
}

func TestRestoreLeavesLoginsAlone(t *testing.T) {
	e := source(t)
	g := newTarget(t)
	storetest.Exec(t, g.st, "CREATE TABLE login (secret TEXT)")
	storetest.Exec(t, g.st, "INSERT INTO login VALUES ('LIVE-SESSION')")
	_, err := g.restore(t, e, "correct horse", false)
	must(t, err)
	s := storetest.String(t, g.st, "SELECT secret FROM login")
	n := storetest.Count(t, g.st, "login")
	if s != "LIVE-SESSION" || n != 1 {
		t.Fatal("the login changed")
	}
}

func TestWrongPassphraseRestoresNothing(t *testing.T) {
	e := source(t)
	g := newTarget(t)
	_, err := g.restore(t, e, "wrong", false)
	if !errors.Is(err, ErrWrongPassphrase) {
		t.Fatalf("err %v", err)
	}
	if n := storetest.Count(t, g.st, "um_chat"); n != 0 {
		t.Fatal("a chat was restored")
	}
	if entries, _ := os.ReadDir(g.media); len(entries) != 0 {
		t.Fatal("a file was restored")
	}
}

func TestDamagedAndMissingPiecesAreReportedRestRestored(t *testing.T) {
	e := source(t)
	keys := e.keys()
	// damage January of c1, remove the photo
	jan := filepath.Join(e.dir, keys.Name(logicalMonth("c1", monthOf(jan2026))))
	b, _ := os.ReadFile(jan)
	b[len(b)-1] ^= 1
	must(t, os.WriteFile(jan, b, 0o600))
	photo := e.keys().Name(logicalMedia(fileHashOf(t, e, "m3")))
	must(t, os.Remove(filepath.Join(e.dir, photo)))
	g := newTarget(t)
	res, err := g.restore(t, e, "correct horse", false)
	must(t, err)
	if len(res.Damaged) != 1 || res.Damaged[0] != logicalMonth("c1", monthOf(jan2026)) || len(res.Missing) != 1 {
		t.Fatalf("damaged %v missing %v", res.Damaged, res.Missing)
	}
	if res.Messages != 4 {
		t.Fatalf("messages %d", res.Messages)
	}
	if m, _, _ := g.st.Message(ctx, "m1"); m.Body != "hello from December" {
		t.Fatal("December was not restored")
	}
	if m, _, _ := g.st.Message(ctx, "m3"); m.Media == nil || m.Media.Path != "" {
		t.Fatalf("photo %+v", m.Media)
	}
}

func fileHashOf(t *testing.T, e *env, id string) string {
	h, err := fileHash(nil, filepath.Join(e.media, id))
	must(t, err)
	return h
}

func TestRestoreWithoutIndex(t *testing.T) {
	e := source(t)
	must(t, os.Remove(filepath.Join(e.dir, e.keys().Name("index"))))
	g := newTarget(t)
	res, err := g.restore(t, e, "correct horse", false)
	must(t, err)
	if res.Messages != 5 || res.Files != 1 || len(res.Extra) == 0 {
		t.Fatalf("%+v", res)
	}
}

func TestDeliveryAfterRestoreShowsEachMessageOnce(t *testing.T) {
	e := source(t)
	g := newTarget(t)
	_, err := g.restore(t, e, "correct horse", false)
	must(t, err)
	inserted, err := g.st.UpsertMessage(ctx, store.Message{ID: "m1", ChatID: "c1", Body: "hello from December", TimestampMS: dec2026})
	must(t, err)
	if inserted {
		t.Fatal("a restored message was inserted again")
	}
	msgs, _ := g.st.Messages(ctx, "c1", 1<<60, "", 50)
	if len(msgs) != 4 {
		t.Fatalf("%d messages", len(msgs))
	}
	// the network gives the photo's reference: the file stays
	_, err = g.st.UpsertMessage(ctx, store.Message{ID: "m3", ChatID: "c1", TimestampMS: dec2026 + 9,
		Media: &store.Media{Kind: "photo", Name: "pic.jpg", MIME: "image/jpeg", Size: 13, Ref: []byte("ref")}})
	must(t, err)
	m, _, _ := g.st.Message(ctx, "m3")
	if m.Media.Path == "" {
		t.Fatal("the restored file was dropped")
	}
}

func TestNothingRestoredIsPending(t *testing.T) {
	e := source(t)
	g := newTarget(t)
	_, err := g.restore(t, e, "correct horse", false)
	must(t, err)
	if n := storetest.Count(t, g.st, "um_message WHERE status IN ('pending', 'failed', 'unknown')"); n != 0 {
		t.Fatal("a restored message could be sent")
	}
}

func TestRestoredFileIsTheOriginal(t *testing.T) {
	e := source(t)
	g := newTarget(t)
	_, err := g.restore(t, e, "correct horse", false)
	must(t, err)
	entries, _ := os.ReadDir(g.media)
	if len(entries) != 1 {
		t.Fatalf("%d files", len(entries))
	}
	path := filepath.Join(g.media, entries[0].Name())
	raw, _ := os.ReadFile(path)
	b, _ := g.st.Files().ReadFile(path)
	if !bytes.Equal(b, []byte("PHOTO-CONTENT")) || bytes.Contains(raw, b) {
		t.Fatal("content differs")
	}
}

func TestSwappedFileIsRejected(t *testing.T) {
	e := source(t)
	name := e.keys().Name(logicalMedia(fileHashOf(t, e, "m3")))
	// a well-formed file of the right name that holds other bytes
	sealed, err := e.keys().sealBytes([]byte("OTHER BYTES"), name)
	must(t, err)
	must(t, os.WriteFile(filepath.Join(e.dir, name), sealed, 0o600))
	g := newTarget(t)
	res, err := g.restore(t, e, "correct horse", false)
	must(t, err)
	if len(res.Damaged) != 1 || res.Files != 0 {
		t.Fatalf("%+v", res)
	}
	if entries, _ := os.ReadDir(g.media); len(entries) != 0 {
		t.Fatal("the wrong file was kept")
	}
}

func TestTwoStoresShareOneFolder(t *testing.T) {
	e := newEnv(t)
	other := newStore(t)
	must(t, other.UpsertChat(ctx, store.Chat{ID: "w1", Name: "Wanda"}))
	addMsg(t, other, "w-m1", "w1", "from whatsapp", dec2026)
	e.chat("c1", "Anna")
	e.msg("m1", "c1", "from messenger", dec2026)
	_, err := run(ctx, job{st: e.st, folder: e.folder, master: e.master, tmpRoot: e.tmp, scope: "messenger", now: e.now})
	must(t, err)
	_, err = run(ctx, job{st: other, folder: e.folder, master: e.master, tmpRoot: e.tmp, scope: "whatsapp-1", now: e.now})
	must(t, err)
	// the first store unsends: only its own files go
	before := len(e.files())
	_, err = e.st.DeleteMessage(ctx, "m1")
	must(t, err)
	_, err = run(ctx, job{st: e.st, folder: e.folder, master: e.master, tmpRoot: e.tmp, scope: "messenger", now: e.now})
	must(t, err)
	if after := len(e.files()); after != before-1 {
		t.Fatalf("files %d -> %d", before, after)
	}
	for _, withoutIndex := range []bool{false, true} {
		if withoutIndex {
			scoped := &runner{keys: e.keys(), scope: "whatsapp-1"}
			must(t, os.Remove(filepath.Join(e.dir, scoped.name("index"))))
		}
		g := newTarget(t)
		res, err := Restore(ctx, g.st, e.folder, "correct horse", g.media, g.tmp, "whatsapp-1", false)
		must(t, err)
		if res.Chats != 1 || res.Messages != 1 {
			t.Fatalf("withoutIndex %v: %+v", withoutIndex, res)
		}
		if _, found, _ := g.st.Chat(ctx, "c1"); found {
			t.Fatal("another store's chat came along")
		}
	}
}

func (e *env) now() time.Time { return e.clock }

func TestFailedRestoreKeepsTheFilesOfMessagesItWouldHaveUnsent(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "Anna")
	e.msg("m1", "c1", "hello", dec2026)
	e.file("m2", "c1", "PHOTO-CONTENT", dec2026+1)
	e.msg("m3", "c1", "after the photo", dec2026+2)
	_, err := e.st.SetReaction(ctx, store.Reaction{EventID: "r1", MessageID: "m3", SenderID: "anna", Emoji: "x", TimestampMS: dec2026 + 3})
	must(t, err)
	_, _, err = e.st.MarkUnsent(ctx, "m2")
	must(t, err)
	e.run(nil)

	g := newTarget(t)
	must(t, g.st.UpsertChat(ctx, store.Chat{ID: "c1", Name: "Anna", Network: "messenger", AccountID: "me"}))
	live := filepath.Join(g.media, "live-m2")
	must(t, os.WriteFile(live, []byte("PHOTO-CONTENT"), 0o600))
	_, err = g.st.UpsertMessage(ctx, store.Message{ID: "m2", ChatID: "c1", Status: "sent", TimestampMS: dec2026 + 1,
		Media: &store.Media{Kind: "photo", Name: "pic.jpg", MIME: "image/jpeg", Size: 13, Path: live}})
	must(t, err)
	// The restore fails on the reaction of m3, after it has unsent m2 in the same piece.
	storetest.FailInserts(t, g.st, "um_reaction")

	_, err = g.restore(t, e, "correct horse", true)
	if err == nil {
		t.Fatal("the restore was meant to fail")
	}
	if m, _, _ := g.st.Message(ctx, "m2"); m.Unsent {
		t.Fatal("the failed restore was not rolled back")
	}
	if _, err := os.Stat(live); err != nil {
		t.Fatalf("a failed restore took the file of a message that is still there: %v", err)
	}
}

func TestARestoreThatStopsBetweenPiecesIsFinishedByTheNext(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "Anna")
	e.msg("m1", "c1", "december", dec2026)
	e.msg("m2", "c1", "january", jan2026)
	_, err := e.st.SetReaction(ctx, store.Reaction{EventID: "r1", MessageID: "m2", SenderID: "anna", Emoji: "x", TimestampMS: jan2026 + 1})
	must(t, err)
	e.run(nil)

	g := newTarget(t)
	storetest.FailInserts(t, g.st, "um_reaction") // the January piece fails, after December is in
	res, err := g.restore(t, e, "correct horse", false)
	if err == nil {
		t.Fatal("the restore was meant to fail")
	}
	if res.Messages != 1 {
		t.Fatalf("the finished piece is not counted: %+v", res)
	}
	var stopped *StoppedError
	if !errors.As(err, &stopped) || stopped.Months != 1 || stopped.OfMonths != 2 || stopped.Messages != 1 {
		t.Fatalf("the error does not carry the counts: %v", err)
	}
	if !strings.Contains(err.Error(), "restored 1 of 2 months") || !strings.Contains(err.Error(), "run it again") {
		t.Fatalf("the message does not say how far it got: %v", err)
	}
	if m, _, _ := g.st.Message(ctx, "m1"); m.Body != "december" {
		t.Fatal("the first piece was lost with the second")
	}
	if m, _, _ := g.st.Message(ctx, "m2"); m.ID != "" {
		t.Fatal("half of a piece was kept")
	}
	storetest.AllowInserts(t, g.st, "um_reaction")

	res, err = g.restore(t, e, "correct horse", true)
	must(t, err)
	if res.Messages != 1 || res.Chats != 0 {
		t.Fatalf("the rerun added %+v", res)
	}
	chat, _, _ := g.st.Chat(ctx, "c1")
	if chat.Preview != "january" || chat.LastActivityMS != jan2026 {
		t.Fatalf("%+v", chat)
	}
	res, err = g.restore(t, e, "correct horse", true)
	must(t, err)
	if res.Messages+res.Chats+res.Files != 0 {
		t.Fatalf("a third restore added %+v", res)
	}
}

func TestRestoredFileIsFoundBySearchAndAnUnsentMessageIsNotThePreview(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "Anna")
	e.msg("m1", "c1", "hello", dec2026+5)
	e.file("m2", "c1", "PHOTO-CONTENT", dec2026+1)
	e.msg("m3", "c1", "taken back", jan2026)
	_, _, err := e.st.MarkUnsent(ctx, "m3")
	must(t, err)
	e.run(nil)

	g := newTarget(t)
	_, err = g.restore(t, e, "correct horse", false)
	must(t, err)
	hits, err := g.st.Search(ctx, "pic", 10)
	must(t, err)
	if len(hits) == 0 {
		t.Fatal("a restored file is not found by its name")
	}
	chat, _, _ := g.st.Chat(ctx, "c1")
	live, _, _ := e.st.Chat(ctx, "c1")
	if chat.Preview != "hello" || live.Preview != "hello" {
		t.Fatalf("preview %q, the live store shows %q", chat.Preview, live.Preview)
	}
}

// A hash that is not 64 hex digits (a piece from a hostile or damaged folder) is damage, not a panic or a path.
func TestRestoreFileRefusesAHashThatIsNotHex(t *testing.T) {
	e := newEnv(t)
	for _, hash := range []string{"short", strings.Repeat("a", 31), "../../../etc/passwd" + strings.Repeat("a", 50), strings.Repeat("g", 64)} {
		r := &runner{files: e.st.Files(), folder: e.folder, keys: e.keys(), tmp: e.tmp, names: map[string]bool{}}
		r.names[r.name(logicalMedia(hash))] = true
		dir := t.TempDir()
		path, state, err := r.restoreFile(hash, dir)
		if err != nil || state != fileDamaged || path != "" {
			t.Errorf("%q: %q %d %v", hash, path, state, err)
		}
		entries, _ := os.ReadDir(dir)
		if len(entries) != 0 {
			t.Errorf("%q: wrote %v", hash, entries)
		}
	}
}

func TestGetBytesUpToRefusesALargeFileWithoutReadingIt(t *testing.T) {
	e := newEnv(t)
	must(t, os.WriteFile(filepath.Join(e.dir, "big.um"), make([]byte, 1000), 0o600))
	must(t, os.WriteFile(filepath.Join(e.dir, "small.um"), make([]byte, 10), 0o600))
	if _, err := getBytesUpTo(e.folder, "big.um", e.tmp, 100); !errors.Is(err, errTooLarge) {
		t.Fatalf("%v", err)
	}
	if b, err := getBytesUpTo(e.folder, "small.um", e.tmp, 100); err != nil || len(b) != 10 {
		t.Fatalf("%d %v", len(b), err)
	}
}
