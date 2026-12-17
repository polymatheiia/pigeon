package core

import (
	"path/filepath"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"

	"unifiedmessenger/engine/fakenet"
	"unifiedmessenger/engine/store"
)

// openWhileConnecting reopens an engine whose network does not finish
// connecting, and checks that Open returns all the same.
func openWhileConnecting(t *testing.T, logged error) (*Engine, *fakenet.Network, string) {
	t.Helper()
	e, net, dir := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	chatID := onlyChat(t, e).ID
	e.Close()
	release := net.HangOnConnect(logged)
	t.Cleanup(release)

	opened := make(chan *Engine, 1)
	go func() {
		e, err := Open(ctx, Config{DataDir: dir, Key: make([]byte, 32), Network: net})
		if err != nil {
			t.Error(err)
		}
		opened <- e
	}()
	select {
	case e = <-opened:
	case <-time.After(5 * time.Second):
		release()
		(<-opened).Close()
		t.Fatal("Open waits for the network to connect")
	}
	t.Cleanup(e.Close)
	return e, net, chatID
}

func requireCloses(t *testing.T, e *Engine) {
	t.Helper()
	closed := make(chan struct{})
	go func() {
		e.Close()
		close(closed)
	}()
	select {
	case <-closed:
	case <-time.After(5 * time.Second):
		t.Fatal("Close waits for the network to connect")
	}
}

// mautrix-meta retries inside Connect for half an hour.
func TestHaltStopsAConnectThatKeepsRetrying(t *testing.T) {
	e, net, chatID := openWhileConnecting(t, httpclient.ErrRateLimited)
	require.Eventually(t, func() bool { return net.CancelledConnects() == 1 }, 5*time.Second, 10*time.Millisecond)
	is, code := e.Halted()
	require.True(t, is)
	require.Equal(t, "rate-limited", code)
	requireRefusesEverything(t, e, chatID)
	require.Len(t, messages(t, e, chatID), 1)
	requireCloses(t, e)
}

func TestNothingIsAskedWhileConnecting(t *testing.T) {
	e, net, chatID := openWhileConnecting(t, nil)
	_, err := e.Send(ctx, chatID, "yo")
	require.ErrorIs(t, err, ErrStarting)
	require.ErrorIs(t, e.MarkRead(ctx, chatID), ErrStarting)
	_, err = e.LoadOlder(ctx, chatID)
	require.ErrorIs(t, err, ErrStarting)
	require.Empty(t, net.Sent())
	require.Zero(t, net.FetchCount("c1"))
	require.Len(t, messages(t, e, chatID), 1)
	requireCloses(t, e)
	require.Equal(t, 1, net.CancelledConnects())
}

// Open returns the error of a step that fails after the database is open.
func TestOpenReportsAStoreFailure(t *testing.T) {
	dir, net := t.TempDir(), fakenet.New()
	open(t, dir, net, nil).Close()
	db, err := store.OpenDB(filepath.Join(dir, "um.db"), make([]byte, 32))
	require.NoError(t, err)
	_, err = db.Exec(ctx, "UPDATE um_version SET version = 999, compat = 999")
	require.NoError(t, err)
	require.NoError(t, db.Close())

	e, err := Open(ctx, Config{DataDir: dir, Key: make([]byte, 32), Network: net})

	require.Error(t, err)
	require.Nil(t, e)
}
