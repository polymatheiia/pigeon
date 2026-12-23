package mobile

import (
	"context"
	"encoding/json"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/stretchr/testify/require"

	"pigeon/engine/backup"
)

// folder is what the app's folder is in these tests.
type folder struct{ backup.DirFolder }

func TestBackupAndRestoreThroughSessions(t *testing.T) {
	s, _, _, chatID := loggedInWithChat(t)
	dir := t.TempDir()
	f := folder{backup.DirFolder{Dir: dir}}

	key, err := s.BackupSetup(f, "a long passphrase")
	require.NoError(t, err)
	require.Len(t, key, 32)
	payload, err := s.BackupRun(f, key, `{"pins":"[\"x\"]"}`, "messenger")
	require.NoError(t, err)
	require.Contains(t, payload, `"written"`)

	// no file holds the text, the chat id or the key
	entries, err := os.ReadDir(dir)
	require.NoError(t, err)
	for _, e := range entries {
		b, err := os.ReadFile(filepath.Join(dir, e.Name()))
		require.NoError(t, err)
		require.NotContains(t, string(b), "hello")
		require.NotContains(t, string(b), chatID)
		require.NotContains(t, string(b), string(key))
	}

	// a wiped install
	fresh, _, _ := openFake(t)
	_, err = fresh.BackupRestore(f, "wrong", "messenger", false)
	require.ErrorContains(t, err, BackupWrongPassphrase)
	out, err := fresh.BackupRestore(f, "a long passphrase", "messenger", false)
	require.NoError(t, err)
	var res struct {
		Chats, Messages int
		Extra           map[string]string
	}
	require.NoError(t, json.Unmarshal([]byte(out), &res))
	require.Equal(t, 1, res.Chats)
	require.Equal(t, 1, res.Messages)
	require.Equal(t, `["x"]`, res.Extra["pins"])
	msgs := messages(t, fresh, chatID)
	require.Len(t, msgs, 1)
	require.Equal(t, "hello", msgs[0]["body"])

	// with chats there, a restore needs the owner's yes
	_, err = fresh.BackupRestore(f, "a long passphrase", "messenger", false)
	require.ErrorContains(t, err, BackupNeedsConfirm)
	out, err = fresh.BackupRestore(f, "a long passphrase", "messenger", true)
	require.NoError(t, err)
	require.Contains(t, out, `"messages":0`)
}

func TestBackupErrorTextsMatchTheEngines(t *testing.T) {
	require.Equal(t, backup.ErrWrongPassphrase.Error(), BackupWrongPassphrase)
	require.Equal(t, backup.ErrWeakPassphrase.Error(), BackupWeakPassphrase)
	require.Equal(t, backup.ErrNeedsConfirm.Error(), BackupNeedsConfirm)
	require.Equal(t, backup.ErrNotBackupFolder.Error(), BackupNotFolder)
	require.Equal(t, backup.ErrNoHeader.Error(), BackupNoBackup)
}

func TestBackupRunRejectsBadExtra(t *testing.T) {
	s, _, _ := openFake(t)
	f := folder{backup.DirFolder{Dir: t.TempDir()}}
	key, err := s.BackupSetup(f, "a long passphrase")
	require.NoError(t, err)
	_, err = s.BackupRun(f, key, `[1]`, "")
	require.Error(t, err)
	_, err = s.BackupRun(f, key, "", "")
	require.NoError(t, err)
}

func TestBackupPackageLogsNothing(t *testing.T) {
	files, err := filepath.Glob("../backup/*.go")
	require.NoError(t, err)
	for _, f := range files {
		if strings.HasSuffix(f, "_test.go") {
			continue
		}
		b, err := os.ReadFile(f)
		require.NoError(t, err)
		for _, banned := range []string{"zerolog", `"log"`, "fmt.Print", "log/slog", "println("} {
			require.NotContains(t, string(b), banned, f)
		}
	}
}

// slowFolder counts the folder calls in flight at once and holds each a moment.
type slowFolder struct {
	folder
	in, most *atomic.Int32
}

func (f slowFolder) enter() func() {
	n := f.in.Add(1)
	for {
		m := f.most.Load()
		if n <= m || f.most.CompareAndSwap(m, n) {
			break
		}
	}
	time.Sleep(2 * time.Millisecond)
	return func() { f.in.Add(-1) }
}
func (f slowFolder) List() (string, error) { defer f.enter()(); return f.folder.List() }
func (f slowFolder) Get(n, d string) error { defer f.enter()(); return f.folder.Get(n, d) }
func (f slowFolder) Put(n, s string) error { defer f.enter()(); return f.folder.Put(n, s) }
func (f slowFolder) Delete(n string) error { defer f.enter()(); return f.folder.Delete(n) }

// A WorkManager run and "Back up now" can overlap; two runs forgetting the same notes lose a delete.
func TestBackupRunsOfOneSessionDoNotOverlap(t *testing.T) {
	s, _, _, _ := loggedInWithChat(t)
	f := slowFolder{folder{backup.DirFolder{Dir: t.TempDir()}}, new(atomic.Int32), new(atomic.Int32)}
	key, err := s.BackupSetup(f, "a long passphrase")
	require.NoError(t, err)
	var wg sync.WaitGroup
	for i := 0; i < 3; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, err := s.BackupRun(f, key, "", "messenger")
			require.NoError(t, err)
		}()
	}
	wg.Wait()
	require.EqualValues(t, 1, f.most.Load(), "folder calls of two runs interleaved")
}

// A backup scope belongs to the account: an account added after a restore is restored with the key the phone
// already holds, not with a passphrase nobody typed again.
func TestBackupRestoreWithTheKeyNeedsNoPassphrase(t *testing.T) {
	s, _, _, chatID := loggedInWithChat(t)
	f := folder{backup.DirFolder{Dir: t.TempDir()}}
	key, err := s.BackupSetup(f, "a long passphrase")
	require.NoError(t, err)
	_, err = s.BackupRun(f, key, "", "messenger")
	require.NoError(t, err)

	fresh, _, _ := openFake(t)
	_, err = fresh.BackupRestoreWithKey(f, []byte("not the key, and not 32 bytes"), "messenger", false)
	require.Error(t, err)
	out, err := fresh.BackupRestoreWithKey(f, key, "messenger", false)
	require.NoError(t, err)
	require.Contains(t, out, `"messages":1`)
	require.Len(t, messages(t, fresh, chatID), 1)
	// a scope that was never backed up restores nothing
	out, err = fresh.BackupRestoreWithKey(f, key, "instagram", true)
	require.NoError(t, err)
	require.Contains(t, out, `"messages":0`)
}

// The app tells "sending too fast" by the code the engine's error leads with, through the real session.
func TestSendRateErrorCarriesItsCodeAcrossTheBoundary(t *testing.T) {
	s, _, _, chatID := loggedInWithChat(t)
	var err error
	for i := 0; i < 100 && err == nil; i++ {
		_, err = s.Send(chatID, "x")
	}
	require.Error(t, err)
	require.Contains(t, err.Error(), ErrCodeSendRate)
}

// stopping calls the session's BackupCancel on its first Put, as the app does when WorkManager gives the work up.
type stopping struct {
	folder
	s *Session
}

func (f stopping) Put(name, src string) error {
	err := f.folder.Put(name, src)
	f.s.BackupCancel()
	return err
}

func TestBackupCancelStopsARunAndIsHarmlessWhenNothingRuns(t *testing.T) {
	s, _, _, _ := loggedInWithChat(t)
	s.BackupCancel() // nothing runs
	dir := t.TempDir()
	f := folder{backup.DirFolder{Dir: dir}}
	key, err := s.BackupSetup(f, "a long passphrase")
	require.NoError(t, err)

	_, err = s.BackupRun(stopping{f, s}, key, "", "messenger")
	require.ErrorIs(t, err, context.Canceled)
	_, err = s.BackupRun(f, key, "", "messenger") // the next run is not cancelled
	require.NoError(t, err)
}

// The restore of an account's scope may come while that account is syncing for the first time: both write the
// same store. What each wrote is there afterwards, and the restore takes the backup lock like every other.
func TestARestoreWhileTheAccountSyncsKeepsWhatBothWrote(t *testing.T) {
	s, _, _, _ := loggedInWithChat(t)
	f := folder{backup.DirFolder{Dir: t.TempDir()}}
	key, err := s.BackupSetup(f, "a long passphrase")
	require.NoError(t, err)
	_, err = s.BackupRun(f, key, "", "messenger")
	require.NoError(t, err)

	fresh, net, _ := openFake(t)
	require.NoError(t, net.AddLogin(t.Context()))
	var wg sync.WaitGroup
	wg.Add(2)
	go func() {
		defer wg.Done()
		for i := 0; i < 20; i++ {
			net.Deliver("c2", "n"+strconv.Itoa(i), "carol", "synced "+strconv.Itoa(i))
		}
	}()
	go func() {
		defer wg.Done()
		_, err := fresh.BackupRestoreWithKey(f, key, "messenger", true)
		require.NoError(t, err)
	}()
	wg.Wait()
	require.Eventually(t, func() bool {
		payload, err := fresh.Chats()
		return len(decode[[]object](t, payload, err)) == 2
	}, 5*time.Second, 10*time.Millisecond)
	payload, err := fresh.Chats()
	var total int
	for _, c := range decode[[]object](t, payload, err) {
		total += len(messages(t, fresh, c["id"].(string)))
	}
	require.Equal(t, 21, total, "the restored message and every synced one")
}
