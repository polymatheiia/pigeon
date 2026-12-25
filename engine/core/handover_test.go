package core

import (
	"context"
	"sync"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"maunium.net/go/mautrix/bridgev2"

	"pigeon/engine/fakenet"
	"pigeon/engine/localmatrix"
)

// handingOver is a network whose history comes from the phone after the login.
type handingOver struct {
	*fakenet.Network
	mu    sync.Mutex
	state string
	tell  func(string)
	loads int
}

func (n *handingOver) HistoryState() string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.state
}

func (n *handingOver) SetOnHistory(tell func(string)) { n.tell = tell }

// A login that is loaded again waits for the history again.
func (n *handingOver) LoadUserLogin(ctx context.Context, login *bridgev2.UserLogin) error {
	n.mu.Lock()
	n.loads++
	n.state = HistoryPending
	n.mu.Unlock()
	return n.Network.LoadUserLogin(ctx, login)
}

func (n *handingOver) report(state string) {
	n.mu.Lock()
	n.state = state
	n.mu.Unlock()
	n.tell(state)
}

func openHandingOver(t *testing.T) (*Engine, *handingOver, map[string]string, func() []string) {
	t.Helper()
	var mu sync.Mutex
	var told []string
	net := &handingOver{Network: fakenet.New()}
	e, err := Open(ctx, Config{
		DataDir: t.TempDir(), Key: make([]byte, 32), Network: net, HistoryDelaySeconds: 1,
		Sink: func(evt localmatrix.Event) {
			if evt.Type == "history" {
				mu.Lock()
				told = append(told, evt.Status)
				mu.Unlock()
			}
		},
	})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	require.NoError(t, net.AddLogin(ctx))
	net.Deliver("c1", "m-c1", "bob", "hi")
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	require.Len(t, chats, 1)
	return e, net, map[string]string{"c1": chats[0].ID}, func() []string {
		mu.Lock()
		defer mu.Unlock()
		return append([]string(nil), told...)
	}
}

// Asking then would find nothing, and the bridge would take that for the start
// of the chat for good.
func TestLoadOlderWaitsForTheHistoryFromThePhone(t *testing.T) {
	e, net, chats, _ := openHandingOver(t)
	for _, state := range []string{HistoryPending, HistoryFailed} {
		net.report(state)
		atStart, err := e.LoadOlder(ctx, chats["c1"])
		require.ErrorIs(t, err, ErrHistoryPending, state)
		require.False(t, atStart)
		require.Zero(t, net.FetchCount("c1"))
		require.False(t, nothingOlder(t, e, chats["c1"]))
	}
	net.report(HistoryDone)
	require.False(t, loadOlder(t, e, chats["c1"]))
	require.Equal(t, 1, net.FetchCount("c1"))
}

func TestTheAppIsToldHowTheHandOverGoes(t *testing.T) {
	e, net, _, told := openHandingOver(t)
	net.report(HistoryPending)
	net.report(HistoryFailed)
	assert.Equal(t, []string{HistoryPending, HistoryFailed}, told())
	assert.Equal(t, HistoryFailed, e.HistoryState())

	// A wait that the engine itself ends is no failure.
	e.haltUntilRestart("test")
	net.report(HistoryFailed)
	assert.Len(t, told(), 2)
}

func TestRetryHistoryConnectsAgainOnlyAfterAFailure(t *testing.T) {
	e, net, chats, _ := openHandingOver(t)
	net.report(HistoryPending)
	loads := net.loads
	require.NoError(t, e.RetryHistory())
	assert.Equal(t, loads, net.loads)

	net.report(HistoryFailed)
	require.NoError(t, e.RetryHistory())
	<-e.Started()
	assert.Greater(t, net.loads, loads)
	assert.Equal(t, HistoryPending, e.HistoryState())
	// The new bridge tells the app as the first did.
	net.report(HistoryDone)
	require.False(t, loadOlder(t, e, chats["c1"]))

	net.report(HistoryFailed)
	e.haltUntilRestart("test")
	assert.ErrorIs(t, e.RetryHistory(), ErrHalted)
}

// A network without a hand over has nothing to say or retry.
func TestNoHistoryStateWithoutAHandOver(t *testing.T) {
	e, _, _ := withChats(t, "c1")
	assert.Empty(t, e.HistoryState())
	assert.NoError(t, e.RetryHistory())
}
