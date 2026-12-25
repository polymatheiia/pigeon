package core

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"

	"github.com/stretchr/testify/require"
	"go.mau.fi/util/dbutil"

	"pigeon/engine/fakenet"
	"pigeon/engine/localmatrix"
	"pigeon/engine/store"
)

// tablesWithRows are the tables that hold anything, without what a new database
// has too.
func tablesWithRows(t *testing.T, e *Engine) []string {
	t.Helper()
	rows, err := e.db.Query(ctx, "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite%' AND name NOT LIKE '%version' AND name NOT LIKE 'um_message_fts%' AND name <> 'kv_store'") // kv_store: the bridge's own notes of a start
	names, err := dbutil.NewRowIterWithError(rows, dbutil.ScanSingleColumn[string], err).AsList()
	require.NoError(t, err)
	var full []string
	for _, name := range names {
		var n int
		require.NoError(t, e.db.QueryRow(ctx, `SELECT COUNT(*) FROM "`+name+`"`).Scan(&n))
		if n > 0 {
			full = append(full, name)
		}
	}
	return full
}

// used is an engine with a login, a chat with a file, and a Telegram chat of the
// same person, with something organised for both.
func used(t *testing.T, s *sink) (e *Engine, net *fakenet.Network, dir string, chat store.Chat) {
	t.Helper()
	dir, net = t.TempDir(), fakenet.New()
	e = open(t, dir, net, s)
	require.NoError(t, net.AddLogin(ctx))
	net.AddChat("c1", fakenet.ChatSpec{Direct: true})
	net.Deliver("c1", "m1", "bob", "a secret word")
	chat = onlyChat(t, e)
	require.NoError(t, os.MkdirAll(filepath.Join(dir, mediaDir), 0o700))
	require.NoError(t, os.WriteFile(filepath.Join(dir, mediaDir, "x.sealed"), []byte("x"), 0o600))
	// As the libraries keep their keys, with tables that point at each other.
	_, err := e.db.Exec(ctx, "CREATE TABLE lib_device (jid TEXT PRIMARY KEY); CREATE TABLE lib_session (jid TEXT REFERENCES lib_device (jid)); INSERT INTO lib_device VALUES ('j'); INSERT INTO lib_session VALUES ('j')")
	require.NoError(t, err)
	return e, net, dir, chat
}

func TestLogOutEndsTheSessionAndLeavesNothing(t *testing.T) {
	s := &sink{}
	e, net, dir, chat := used(t, s)
	require.NoError(t, e.Pin(ctx, ref(chat), true))
	_, err := e.Schedule(ctx, chat.ID, "later", 1<<50)
	require.NoError(t, err)

	ended, err := e.LogOut(ctx, logOutConfirmation)
	require.NoError(t, err)
	require.True(t, ended)
	require.Equal(t, 1, net.Logouts())
	require.Empty(t, tablesWithRows(t, e))
	require.NoDirExists(t, filepath.Join(dir, mediaDir))
	require.NoFileExists(t, filepath.Join(dir, leavingFile))
	in, err := e.LoggedIn(ctx)
	require.NoError(t, err)
	require.False(t, in)
	// The connection that ends is no warning, and nothing is said to have stopped.
	notHalted(t, e)
	require.True(t, s.has(localmatrix.Event{Type: "state", Status: "logged-out"}))
	require.False(t, s.has(localmatrix.Event{Type: "state", Status: "halted", Detail: "fake-logged-out"}))

	// As before the first login: the next one works, now and after a restart.
	require.NoError(t, net.AddLogin(ctx))
	net.Deliver("c2", "m2", "ann", "new")
	require.Equal(t, "new", onlyChat(t, e).Preview)
	hits, err := e.SearchAll(ctx, "secret")
	require.NoError(t, err)
	require.Empty(t, hits)
	e.Close()
	require.Equal(t, "new", onlyChat(t, open(t, dir, net, nil)).Preview)
}

func TestLogOutKeepsTheOtherNetworks(t *testing.T) {
	e, _, _, chat := used(t, nil)
	tg := telegramChat(t, e, "t1", Member{Name: "Bob on Telegram", Preview: "tg"})
	require.NoError(t, e.LinkChats(ctx, ref(chat), store.ChatRef{Network: "telegram", ChatID: "t1"}))
	person := personOf(t, e, chat)
	require.NoError(t, e.SetPersonName(ctx, person, "Bobby"))
	require.NoError(t, e.Pin(ctx, ref(chat), true))
	require.NoError(t, e.SetPersonPicture(ctx, person, ref(chat)))

	_, err := e.LogOut(ctx, logOutConfirmation)
	require.NoError(t, err)
	rows := people(t, e, tg)
	require.Len(t, rows, 1)
	require.Equal(t, person, rows[0].PersonID)
	require.Equal(t, "Bobby", rows[0].Name)
	require.Equal(t, "telegram", rows[0].Picture.Network)
	require.Len(t, rows[0].Members, 1)
	organised, err := e.st.OrganiseByPerson(ctx)
	require.NoError(t, err)
	require.Equal(t, []int64{person}, organised.PinnedPeople, "the pin is the person's")
}

// After an account warning nothing more is sent, not even this.
func TestLogOutAfterAHaltOnlyRemovesTheData(t *testing.T) {
	e, net, dir, _ := used(t, nil)
	e.halt("checkpoint")
	ended, err := e.LogOut(ctx, logOutConfirmation)
	require.NoError(t, err)
	require.False(t, ended)
	require.Zero(t, net.Logouts())
	require.Empty(t, tablesWithRows(t, e))
	notHalted(t, e)
	require.NoFileExists(t, filepath.Join(dir, haltFile))
}

func TestLogOutSaysWhenTheNetworkRefused(t *testing.T) {
	e, net, _, _ := used(t, nil)
	net.FailLogouts(errors.New("no route to host"))
	ended, err := e.LogOut(ctx, logOutConfirmation)
	require.NoError(t, err)
	require.False(t, ended)
	require.Empty(t, tablesWithRows(t, e))
	notHalted(t, e)
}

// Only what goes wrong while ending the session counts, not whatever else the
// engine logs meanwhile.
func TestLogOutIgnoresAnotherErrorLoggedMeanwhile(t *testing.T) {
	e, net, _, _ := used(t, nil)
	net.FailElsewhereDuringLogout(errors.New("a download broke off"))
	ended, err := e.LogOut(ctx, logOutConfirmation)
	require.NoError(t, err)
	require.True(t, ended)
	require.Equal(t, 1, net.Logouts())
	notHalted(t, e)
}

func TestLogOutCutShortIsFinishedAtTheNextStart(t *testing.T) {
	e, net, dir, _ := used(t, nil)
	e.halt("checkpoint")
	e.Close()
	connects := net.Connects()
	require.NoError(t, os.WriteFile(filepath.Join(dir, leavingFile), nil, 0o600))
	e = open(t, dir, net, nil)
	require.Empty(t, tablesWithRows(t, e))
	require.Equal(t, connects, net.Connects(), "the login was connected again")
	require.NoFileExists(t, filepath.Join(dir, leavingFile))
	notHalted(t, e)
}

func TestLogOutIsRefused(t *testing.T) {
	e, net, _, chat := used(t, nil)
	_, err := e.LogOut(ctx, "yes")
	require.Error(t, err)
	require.NoError(t, e.BackupExclusive(func() error {
		_, err := e.LogOut(ctx, logOutConfirmation)
		require.ErrorIs(t, err, ErrBackupRuns)
		return nil
	}))
	e.login.mu.Lock()
	_, err = e.LogOut(ctx, logOutConfirmation)
	e.login.mu.Unlock()
	require.ErrorIs(t, err, ErrLoginBusy)
	require.Zero(t, net.Logouts())
	require.Equal(t, chat.ID, onlyChat(t, e).ID)
}

// The real connector with its own tables: they are dropped and made again, and
// nothing is left of what they held.
func TestLogOutWithMessengersOwnTables(t *testing.T) {
	network, _, err := NewMeta()
	require.NoError(t, err)
	e, err := Open(context.Background(), Config{DataDir: t.TempDir(), Key: make([]byte, 32), Network: network})
	require.NoError(t, err)
	defer e.Close()
	<-e.Started()
	schema := func() string {
		rows, err := e.db.Query(ctx, "SELECT name FROM sqlite_master WHERE name NOT LIKE 'um_%' ORDER BY name")
		names, err := dbutil.NewRowIterWithError(rows, dbutil.ScanSingleColumn[string], err).AsList()
		require.NoError(t, err)
		return strings.Join(names, " ")
	}
	before := schema()
	require.Contains(t, before, "whatsmeow_device")
	_, err = e.db.Exec(ctx, "INSERT INTO whatsmeow_lid_map (lid, pn) VALUES ('1', '2')")
	require.NoError(t, err)

	ended, err := e.LogOut(ctx, logOutConfirmation)
	require.NoError(t, err)
	require.False(t, ended, "there was no login")
	require.Equal(t, before, schema())
	require.Empty(t, tablesWithRows(t, e))
	notHalted(t, e)
}

func TestForgetNetworkRemovesOnlyThatNetwork(t *testing.T) {
	e, _, _, chat := used(t, nil)
	telegramChat(t, e, "t1", Member{Name: "Ann"})
	require.NoError(t, e.LinkChat(ctx, "whatsapp1", "w1", false))
	wa := store.ChatRef{Network: "whatsapp1", ChatID: "w1"}
	require.NoError(t, e.LinkChats(ctx, ref(chat), wa))
	require.NoError(t, e.Registry().NetworkChanged(ctx, "whatsapp1", []Member{{ChatID: "w1", Name: "Bob"}, {ChatID: "w2", Name: "Cy"}}))

	require.NoError(t, e.ForgetNetwork(ctx, "whatsapp1"))
	rows, err := e.Registry().Rows(ctx)
	require.NoError(t, err)
	require.Len(t, rows, 1)
	require.Equal(t, chat.ID, rows[0].Members[0].ChatID)
	links, err := e.st.PersonOfAll(ctx)
	require.NoError(t, err)
	require.Len(t, links, 2, "Messenger's and Telegram's")
	require.Error(t, e.ForgetNetwork(ctx, store.NetworkMessenger))
}
