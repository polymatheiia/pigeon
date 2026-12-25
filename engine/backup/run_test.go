package backup

import (
	"bytes"
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"testing"
	"time"

	"pigeon/engine/store"
	"pigeon/engine/store/storetest"
)

type env struct {
	t      *testing.T
	st     *store.Store
	dir    string
	folder Folder
	tmp    string
	master []byte
	media  string
	clock  time.Time
	timed  bool // the owner wants the messages that disappear in the backup
}

func newEnv(t *testing.T) *env {
	t.Helper()
	e := &env{t: t, st: newStore(t), dir: t.TempDir(), tmp: t.TempDir(), media: t.TempDir(),
		clock: time.Date(2026, 12, 17, 3, 0, 0, 0, time.UTC)}
	e.folder = DirFolder{Dir: e.dir}
	master, err := setup(e.folder, "correct horse", e.tmp, fast)
	must(t, err)
	e.master = master
	return e
}

func (e *env) run(extra map[string]string) Result {
	e.t.Helper()
	res, err := e.runErr(e.folder, extra)
	must(e.t, err)
	return res
}

func (e *env) runErr(f Folder, extra map[string]string) (Result, error) {
	e.clock = e.clock.Add(time.Hour)
	return run(ctx, job{st: e.st, folder: f, master: e.master, extra: extra, tmpRoot: e.tmp,
		now: func() time.Time { return e.clock }, keepTimed: e.timed})
}

func (e *env) chat(id, name string) {
	e.t.Helper()
	must(e.t, e.st.UpsertChat(ctx, store.Chat{ID: id, Name: name, Network: "messenger", AccountID: "me"}))
}

func (e *env) msg(id, chat, body string, ts int64) {
	e.t.Helper()
	addMsg(e.t, e.st, id, chat, body, ts)
}

// file puts bytes in the media cache and records them as the message's file.
func (e *env) file(msgID, chat string, content string, ts int64) string {
	e.t.Helper()
	path := filepath.Join(e.media, msgID)
	must(e.t, os.WriteFile(path, []byte(content), 0o600))
	_, err := e.st.UpsertMessage(ctx, store.Message{ID: msgID, ChatID: chat, Status: "sent", TimestampMS: ts,
		Media: &store.Media{Kind: "photo", Name: "pic.jpg", MIME: "image/jpeg", Size: int64(len(content)), Path: path}})
	must(e.t, err)
	return path
}

func (e *env) files() map[string][]byte {
	e.t.Helper()
	out := map[string][]byte{}
	entries, err := os.ReadDir(e.dir)
	must(e.t, err)
	for _, ent := range entries {
		b, err := os.ReadFile(filepath.Join(e.dir, ent.Name()))
		must(e.t, err)
		out[ent.Name()] = b
	}
	return out
}

func (e *env) keys() *Keys {
	k, err := KeysFromMaster(e.master)
	must(e.t, err)
	return k
}

func (e *env) readMonth(chat string, ts int64) (monthPiece, bool) {
	e.t.Helper()
	r := &runner{folder: e.folder, keys: e.keys(), tmp: e.tmp, names: map[string]bool{}}
	for n := range e.files() {
		r.names[n] = true
	}
	var p monthPiece
	found, err := r.getPiece(logicalMonth(chat, monthOf(ts)), &p)
	must(e.t, err)
	return p, found
}

func (e *env) allBytes() []byte {
	var all []byte
	for _, b := range e.files() {
		all = append(all, b...)
	}
	return all
}

const dec2026 = int64(1_765_000_000_000) // 2025-12-06
const jan2026 = int64(1_768_000_000_000) // 2026-01-09

func TestRunWritesNothingReadable(t *testing.T) {
	e := newEnv(t)
	e.chat("chat-id-777", "Anna Kowalska")
	e.msg("m1", "chat-id-777", "the secret plan", dec2026)
	e.file("m2", "chat-id-777", "PHOTO-BYTES-UNIQUE", dec2026+1)
	// A login the bridge keeps in the same database must stay out.
	storetest.Exec(t, e.st, "CREATE TABLE login (secret TEXT)")
	storetest.Exec(t, e.st, "INSERT INTO login VALUES ('SESSION-TOKEN-xyz')")
	e.run(map[string]string{"theme": "dark-setting"})
	all := e.allBytes()
	for _, word := range []string{"secret plan", "Anna", "Kowalska", "PHOTO-BYTES", "pic.jpg", "SESSION-TOKEN", "dark-setting",
		"chat-id-777", "messenger", "chat/", "um_", "sqlite", string(testKey()), string(e.master)} {
		if bytes.Contains(all, []byte(word)) {
			t.Errorf("a file contains %q", word)
		}
	}
	for name := range e.files() {
		if name != HeaderName && !strings.HasSuffix(name, ".um") {
			t.Errorf("odd file name %q", name)
		}
	}
}

func TestSecondRunWritesNothing(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "A")
	e.msg("m1", "c1", "hi", dec2026)
	e.file("m2", "c1", "photo", dec2026+1)
	first := e.run(nil)
	if first.Written == 0 {
		t.Fatal("first run wrote nothing")
	}
	before := e.files()
	second := e.run(nil)
	if second.Written != 0 || second.Deleted != 0 {
		t.Fatalf("second run %+v", second)
	}
	if fmt.Sprint(before) != fmt.Sprint(e.files()) {
		t.Fatal("files changed")
	}
}

func TestNewMessageRewritesOnePiece(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "A")
	e.msg("m1", "c1", "old", dec2026)
	e.msg("m2", "c1", "january", jan2026)
	e.run(nil)
	before := e.files()
	e.msg("m3", "c1", "new in december", dec2026+5)
	res := e.run(nil)
	if res.Written != 1 {
		t.Fatalf("written %d", res.Written)
	}
	changed := 0
	for n, b := range e.files() {
		if !bytes.Equal(before[n], b) {
			changed++
		}
	}
	if changed != 1 {
		t.Fatalf("changed %d files", changed)
	}
	p, _ := e.readMonth("c1", dec2026)
	if len(p.Messages) != 2 {
		t.Fatalf("december has %d", len(p.Messages))
	}
}

func TestMediaIsStoredOnce(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "A")
	e.chat("c2", "B")
	e.file("m1", "c1", "SAME-BYTES", dec2026)
	e.file("m2", "c2", "SAME-BYTES", dec2026)
	e.run(nil)
	// header, index, app, two month pieces, one media file
	if n := len(e.files()); n != 6 {
		t.Fatalf("%d files", n)
	}
}

func TestEditReplacesText(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "A")
	e.msg("m1", "c1", "typo text", dec2026)
	e.run(nil)
	must(t, e.st.EditMessage(ctx, "m1", "fixed text"))
	e.run(nil)
	p, _ := e.readMonth("c1", dec2026)
	if len(p.Messages) != 1 || p.Messages[0].Body != "fixed text" {
		t.Fatalf("%+v", p.Messages)
	}
}

func TestUnsentTextAndMediaLeave(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "A")
	e.msg("m1", "c1", "keep me", dec2026)
	e.msg("m2", "c1", "unsend me", dec2026+1)
	e.file("m3", "c1", "UNSENT-PHOTO", dec2026+2)
	e.run(nil)
	files := len(e.files())
	_, err := e.st.DeleteMessage(ctx, "m2")
	must(t, err)
	_, err = e.st.DeleteMessage(ctx, "m3")
	must(t, err)
	res := e.run(nil)
	if res.Deleted != 1 || len(e.files()) != files-1 {
		t.Fatalf("deleted %d, files %d -> %d", res.Deleted, files, len(e.files()))
	}
	p, _ := e.readMonth("c1", dec2026)
	if len(p.Messages) != 1 || p.Messages[0].Body != "keep me" {
		t.Fatalf("%+v", p.Messages)
	}
}

func TestDeletedChatLeaves(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "A")
	e.chat("c2", "B")
	e.msg("m1", "c1", "one", dec2026)
	e.msg("m2", "c2", "two", dec2026)
	e.run(nil)
	_, err := e.st.DeleteChat(ctx, "c1")
	must(t, err)
	e.run(nil)
	if _, found := e.readMonth("c1", dec2026); found {
		t.Fatal("deleted chat is still in the backup")
	}
	if _, found := e.readMonth("c2", dec2026); !found {
		t.Fatal("the other chat is gone")
	}
}

func TestContentTheStoreLacksStays(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "A")
	e.msg("m1", "c1", "old message", dec2026)
	path := e.file("m2", "c1", "cached photo", dec2026+1)
	e.run(nil)
	// The cache evicted the file, and a new install of the store lacks the old message.
	must(t, os.Remove(path))
	must(t, e.st.ClearTombstones(ctx, 1<<30))
	storetest.Exec(t, e.st, "UPDATE um_media SET path = ''")
	e.msg("m3", "c1", "newer", dec2026+2)
	e.run(nil)
	p, _ := e.readMonth("c1", dec2026)
	if len(p.Messages) != 3 {
		t.Fatalf("%d messages", len(p.Messages))
	}
	var m2 pmsg
	for _, m := range p.Messages {
		if m.ID == "m2" {
			m2 = m
		}
	}
	if m2.Media == nil || m2.Media.Hash == "" {
		t.Fatalf("the photo is not in the backup any more: %+v", m2)
	}
	// And a store that has none of them leaves everything alone.
	other := newStore(t)
	before := e.files()
	_, err := run(ctx, job{st: other, folder: e.folder, master: e.master, tmpRoot: e.tmp, now: time.Now})
	must(t, err)
	if fmt.Sprint(before) != fmt.Sprint(e.files()) {
		t.Fatal("an empty install changed the folder")
	}
}

func TestOnlySettledMessagesOfRealChats(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "A")
	e.msg("m1", "c1", "sent text", dec2026)
	for i, status := range []string{"pending", "failed", "unknown"} {
		_, err := e.st.UpsertMessage(ctx, store.Message{ID: "x" + status, ChatID: "c1", Body: "unsent " + status, Status: status, TimestampMS: dec2026 + int64(i) + 1})
		must(t, err)
	}
	must(t, e.st.UpsertChat(ctx, store.Chat{ID: "req", Name: "Stranger"}))
	e.msg("r1", "req", "hello stranger", dec2026)
	must(t, e.st.SetRequest(ctx, "req", true))
	e.run(nil)
	p, _ := e.readMonth("c1", dec2026)
	if len(p.Messages) != 1 {
		t.Fatalf("%+v", p.Messages)
	}
	if _, found := e.readMonth("req", dec2026); found {
		t.Fatal("a request is in the backup")
	}
}

// failing makes the nth Put fail.
type failing struct {
	Folder
	at, puts int
}

func (f *failing) Put(name, src string) error {
	f.puts++
	if f.puts == f.at {
		return errors.New("disk full")
	}
	return f.Folder.Put(name, src)
}

func TestInterruptedRunKeepsLastBackupUsable(t *testing.T) {
	for at := 1; at <= 8; at++ {
		t.Run(fmt.Sprint(at), func(t *testing.T) {
			e := newEnv(t)
			e.chat("c1", "A")
			e.msg("m1", "c1", "first", dec2026)
			e.file("m2", "c1", "photo-one", dec2026+1)
			e.run(nil)
			want := e.files()
			e.msg("m3", "c1", "second", dec2026+3)
			e.msg("m4", "c1", "january", jan2026)
			e.file("m5", "c1", "photo-two", jan2026+1)
			_, err := e.st.DeleteMessage(ctx, "m1")
			must(t, err)
			_, err = e.runErr(&failing{Folder: e.folder, at: at}, nil)
			// The last backup is still all there: every file it had is whole, or was replaced by a whole one.
			if err != nil {
				e.assertReadable(want)
			}
			e.run(nil)
			p, _ := e.readMonth("c1", dec2026)
			var bodies []string
			for _, m := range p.Messages {
				bodies = append(bodies, m.Body)
			}
			if !slices.Equal(bodies, []string{"", "second"}) {
				t.Fatalf("after the retry: %v", bodies)
			}
		})
	}
}

// assertReadable opens every file that was in the last backup and still exists.
func (e *env) assertReadable(was map[string][]byte) {
	e.t.Helper()
	keys := e.keys()
	for name := range e.files() {
		if name == HeaderName {
			continue
		}
		b, err := os.ReadFile(filepath.Join(e.dir, name))
		must(e.t, err)
		if _, err := keys.openBytes(b, name); err != nil {
			e.t.Fatalf("file %s is damaged: %v", name, err)
		}
	}
	for name := range was {
		if _, err := os.Stat(filepath.Join(e.dir, name)); err != nil && !strings.HasSuffix(name, ".um") {
			e.t.Fatalf("file %s was lost", name)
		}
	}
}

func TestWrongPassphraseWritesNothing(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "A")
	e.msg("m1", "c1", "x", dec2026)
	e.run(nil)
	before := e.files()
	if _, err := setup(e.folder, "wrong", e.tmp, fast); !errors.Is(err, ErrWrongPassphrase) {
		t.Fatalf("setup: %v", err)
	}
	e.master = bytes.Repeat([]byte{4}, 32)
	if _, err := e.runErr(e.folder, nil); !errors.Is(err, ErrWrongPassphrase) {
		t.Fatalf("run: %v", err)
	}
	if fmt.Sprint(before) != fmt.Sprint(e.files()) {
		t.Fatal("the folder changed")
	}
}

func TestWeakPassphraseMakesNoFolder(t *testing.T) {
	for _, weak := range []string{"", "short one", "aaaaaaaaaaaaaaaaaaaa", "121212121212", "zażółć gęśl"} {
		dir := t.TempDir()
		if _, err := setup(DirFolder{Dir: dir}, weak, t.TempDir(), fast); !errors.Is(err, ErrWeakPassphrase) {
			t.Fatalf("%q: %v", weak, err)
		}
		if left, err := os.ReadDir(dir); err != nil || len(left) > 0 {
			t.Fatalf("%q left %v, %v", weak, left, err)
		}
	}
}

// The rule is newer than some folders, and they must stay reachable.
func TestAFolderWithAWeakPassphraseStillOpens(t *testing.T) {
	folder, tmp := DirFolder{Dir: t.TempDir()}, t.TempDir()
	h, keys, err := newHeader("8 chars.", fast)
	must(t, err)
	must(t, putBytes(folder, HeaderName, h.Marshal(), tmp))
	master, err := setup(folder, "8 chars.", tmp, fast)
	must(t, err)
	if !bytes.Equal(master, keys.Master()) {
		t.Fatal("another key")
	}
}

func TestFolderWithOtherFilesIsRefused(t *testing.T) {
	dir := t.TempDir()
	must(t, os.WriteFile(filepath.Join(dir, "photos.zip"), []byte("mine"), 0o600))
	if _, err := setup(DirFolder{Dir: dir}, "pass", t.TempDir(), fast); !errors.Is(err, ErrNotBackupFolder) {
		t.Fatalf("setup: %v", err)
	}
	st := newStore(t)
	_, err := run(ctx, job{st: st, folder: DirFolder{Dir: dir}, master: bytes.Repeat([]byte{1}, 32), tmpRoot: t.TempDir(), now: time.Now})
	if !errors.Is(err, ErrNotBackupFolder) {
		t.Fatalf("run: %v", err)
	}
	if entries, _ := os.ReadDir(dir); len(entries) != 1 {
		t.Fatal("the folder changed")
	}
}

func TestExtraKeptAcrossRuns(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "A")
	e.run(map[string]string{"pins": `["c1"]`, "snooze": "x"})
	e.run(map[string]string{"snooze": "y"})
	r := &runner{folder: e.folder, keys: e.keys(), tmp: e.tmp, names: map[string]bool{}}
	for n := range e.files() {
		r.names[n] = true
	}
	var app appPiece
	_, err := r.getPiece("app", &app)
	must(t, err)
	if app.Extra["pins"] != `["c1"]` || app.Extra["snooze"] != "y" {
		t.Fatalf("%v", app.Extra)
	}
}

func TestLinksAreBackedUpAndUnlinkRemoves(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "A")
	_, err := e.st.LinkChat(ctx, "telegram", "tg9", false)
	must(t, err)
	e.run(nil)
	read := func() appPiece {
		r := &runner{folder: e.folder, keys: e.keys(), tmp: e.tmp, names: map[string]bool{}}
		for n := range e.files() {
			r.names[n] = true
		}
		var app appPiece
		_, err := r.getPiece("app", &app)
		must(t, err)
		return app
	}
	if got := read(); len(got.Links) != 2 {
		t.Fatalf("links %+v", got.Links)
	}
	must(t, e.st.UnlinkChat(ctx, "telegram", "tg9"))
	e.run(nil)
	if got := read(); len(got.Links) != 1 {
		t.Fatalf("links after unlink %+v", got.Links)
	}
}

// has says whether the folder holds the file of a logical piece.
func (e *env) has(logical string) bool {
	e.t.Helper()
	r := &runner{keys: e.keys()}
	_, err := os.Stat(filepath.Join(e.dir, r.name(logical)))
	return err == nil
}

// A run that finds the index gone must track the pieces it skips, or a later delete never reaches them.
func TestPiecesAfterALostIndexStillLeaveWhenTheirChatIsDeleted(t *testing.T) {
	for _, damage := range []string{"removed", "garbled"} {
		t.Run(damage, func(t *testing.T) {
			e := newEnv(t)
			e.chat("c1", "A")
			e.chat("c2", "B")
			e.msg("m1", "c1", "one", dec2026)
			e.file("m2", "c2", "photo", dec2026)
			e.run(nil)
			r := &runner{keys: e.keys()}
			idx := filepath.Join(e.dir, r.name("index"))
			if damage == "removed" {
				must(t, os.Remove(idx))
			} else {
				must(t, os.WriteFile(idx, []byte("garbage"), 0o600))
			}
			e.run(nil) // nothing changed, the index is rebuilt
			_, err := e.st.DeleteChat(ctx, "c1")
			must(t, err)
			e.run(nil)
			if e.has(logicalMonth("c1", monthOf(dec2026))) {
				t.Fatal("the deleted chat's text is still in the backup folder")
			}
			if !e.has(logicalMonth("c2", monthOf(dec2026))) {
				t.Fatal("the other chat is gone")
			}
		})
	}
}

// failDelete makes every Delete fail while on.
type failDelete struct {
	Folder
	on bool
}

func (f *failDelete) Delete(name string) error {
	if f.on {
		return errors.New("busy")
	}
	return f.Folder.Delete(name)
}

// A file that could not be deleted is retried; but not when this run has since written the same name again.
func TestPendingDeleteSparesAFileTheRunWritesAgain(t *testing.T) {
	e := newEnv(t)
	fd := &failDelete{Folder: e.folder, on: true}
	e.chat("c1", "A")
	e.msg("m1", "c1", "one", dec2026)
	e.run(nil)
	_, err := e.st.DeleteChat(ctx, "c1")
	must(t, err)
	_, err = e.runErr(fd, nil) // the piece should go, but the delete fails: it is pending
	must(t, err)
	fd.on = false
	e.chat("c1", "A") // the chat comes back with a message in the same month
	e.msg("m9", "c1", "back", dec2026)
	_, err = e.runErr(fd, nil)
	must(t, err)
	if !e.has(logicalMonth("c1", monthOf(dec2026))) {
		t.Fatal("the piece written this run was deleted from the pending list")
	}
	if p, found := e.readMonth("c1", dec2026); !found || len(p.Messages) != 1 {
		t.Fatalf("%+v", p)
	}
}

// A run holds one piece's messages at a time, not the whole history.
func TestRunHoldsOnePiecesMessagesAtATime(t *testing.T) {
	e := newEnv(t)
	peak := 0
	heldHook = func(n int) { peak = max(peak, n) }
	t.Cleanup(func() { heldHook = func(int) {} })
	for _, c := range []string{"c1", "c2", "c3"} {
		e.chat(c, c)
		for i := 0; i < 30; i++ {
			e.msg(fmt.Sprintf("%s-a%d", c, i), c, "text", dec2026+int64(i))
			e.msg(fmt.Sprintf("%s-b%d", c, i), c, "text", jan2026+int64(i))
		}
	}
	e.run(nil)
	if peak == 0 || peak > 30 {
		t.Fatalf("a run held %d messages at once; a month has 30", peak)
	}
	if p, _ := e.readMonth("c2", jan2026); len(p.Messages) != 30 {
		t.Fatalf("%d", len(p.Messages))
	}
}

// cancelling cancels the run's context after its first Put, as the app does when the work is given up.
type cancelling struct {
	Folder
	cancel context.CancelFunc
	puts   int
}

func (f *cancelling) Put(name, src string) error {
	f.puts++
	err := f.Folder.Put(name, src)
	f.cancel()
	return err
}

// A run the app stops (WorkManager gives it up) ends between two pieces instead of finishing a whole backup.
func TestCancelledRunStopsBeforeTheNextPiece(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "A")
	e.msg("m1", "c1", "first", dec2026)
	e.msg("m2", "c1", "january", jan2026)
	e.msg("m3", "c1", "february", jan2026+3_000_000_000)
	cancelled, cancel := context.WithCancel(ctx)
	f := &cancelling{Folder: e.folder, cancel: cancel}
	e.clock = e.clock.Add(time.Hour)
	_, err := run(cancelled, job{st: e.st, folder: f, master: e.master, tmpRoot: e.tmp, now: func() time.Time { return e.clock }})
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("got %v", err)
	}
	if f.puts != 1 {
		t.Fatalf("a cancelled run put %d files", f.puts)
	}
	e.run(nil)
	if _, ok := e.readMonth("c1", jan2026+3_000_000_000); !ok {
		t.Fatal("the run after the stop did not make the backup")
	}
}

// Logging out is not deleting: the backup keeps the chats, and still learns of
// what is deleted later.
func TestLogOutLeavesTheBackup(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "A")
	e.msg("m1", "c1", "one", dec2026)
	e.file("m2", "c1", "photo", dec2026+1)
	e.run(nil)
	paths, err := e.st.ForgetNetwork(ctx, store.NetworkMessenger)
	must(t, err)
	if len(paths) != 1 {
		t.Fatalf("%d files to remove", len(paths))
	}
	e.chat("c2", "B")
	e.msg("m3", "c2", "two", dec2026)
	e.run(nil)
	if p, _ := e.readMonth("c1", dec2026); len(p.Messages) != 2 {
		t.Fatalf("%d messages of the old login are in the backup", len(p.Messages))
	}
	_, err = e.st.DeleteChat(ctx, "c2")
	must(t, err)
	e.run(nil)
	if _, found := e.readMonth("c2", dec2026); found {
		t.Fatal("a chat deleted after the log out is still in the backup")
	}
}
