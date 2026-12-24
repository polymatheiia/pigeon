package core

import (
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/table"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/id"

	"pigeon/engine/fakenet"
)

// withChats opens a logged-in engine with a chat for each name and returns the
// chat IDs by name.
func withChats(t *testing.T, names ...string) (*Engine, *fakenet.Network, map[string]string) {
	t.Helper()
	net := fakenet.New()
	e, err := Open(ctx, Config{DataDir: t.TempDir(), Key: make([]byte, 32), Network: net, HistoryDelaySeconds: 1})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	require.NoError(t, net.AddLogin(ctx))
	for _, name := range names {
		net.Deliver(name, "m-"+name, "bob", "hi")
	}
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	ids := map[string]string{}
	for _, chat := range chats {
		ids[chat.Name] = chat.ID
	}
	require.Len(t, ids, len(names))
	return e, net, ids
}

func portalKey(name string) networkid.PortalKey {
	return networkid.PortalKey{ID: networkid.PortalID(name), Receiver: "self"}
}

func task(t *testing.T, e *Engine, name string) *database.BackfillTask {
	t.Helper()
	found, err := e.br.DB.BackfillTask.GetNextForPortal(ctx, portalKey(name), true)
	require.NoError(t, err)
	require.NotNil(t, found)
	return found
}

func loadOlder(t *testing.T, e *Engine, chatID string) bool {
	t.Helper()
	atStart, err := e.LoadOlder(ctx, chatID)
	require.NoError(t, err)
	return atStart
}

func nothingOlder(t *testing.T, e *Engine, chatID string) bool {
	t.Helper()
	none, err := e.NothingOlder(ctx, chatID)
	require.NoError(t, err)
	return none
}

func TestNothingFetchedWhenIdle(t *testing.T) {
	e, net, _ := withChats(t, "c1", "c2", "c3")
	for _, name := range []string{"c1", "c2", "c3"} {
		// New tasks otherwise wait a minute, and nothing would be proven.
		due := task(t, e, name)
		due.NextDispatchMinTS = time.Now().Add(-time.Minute)
		if name == "c2" {
			due.BatchCount = -1
		}
		require.NoError(t, e.br.DB.BackfillTask.Upsert(ctx, due))
	}
	e.br.WakeupBackfillQueue()
	time.Sleep(3 * time.Second)
	require.Zero(t, net.FetchCount("c1"))
	require.Zero(t, net.FetchCount("c2"))
	require.Zero(t, net.FetchCount("c3"))
}

func TestLoadOlderFetchesOnePage(t *testing.T) {
	e, net, chats := withChats(t, "c1", "c2")
	require.False(t, loadOlder(t, e, chats["c1"]))
	require.Equal(t, 1, net.FetchCount("c1"))
	require.Zero(t, net.FetchCount("c2"))
	require.Len(t, messages(t, e, chats["c1"]), 3)

	require.False(t, loadOlder(t, e, chats["c1"]))
	require.Equal(t, 2, net.FetchCount("c1"))
	list := messages(t, e, chats["c1"])
	require.Len(t, list, 5)
	require.Equal(t, "old 2.2", list[0].Body)
	require.Equal(t, "hi", list[4].Body)
}

func TestLoadOlderWithoutTask(t *testing.T) {
	e, net, chats := withChats(t, "c1")
	require.NoError(t, e.br.DB.BackfillTask.Delete(ctx, portalKey("c1")))
	require.False(t, loadOlder(t, e, chats["c1"]))
	require.Equal(t, 1, net.FetchCount("c1"))
}

func TestLoadOlderStopsAtStart(t *testing.T) {
	e, net, chats := withChats(t, "c1")
	net.EndHistory("c1")
	require.False(t, loadOlder(t, e, chats["c1"]))
	require.True(t, loadOlder(t, e, chats["c1"]))
	require.Equal(t, 1, net.FetchCount("c1"))
}

// NothingOlder is what the button for older messages hangs on: it is read from
// the store, and asks the network nothing.
func TestNothingOlderIsKnownWithoutAsking(t *testing.T) {
	e, net, chats := withChats(t, "c1", "c2")
	net.EndHistory("c1")
	require.False(t, nothingOlder(t, e, chats["c1"]), "never asked: there may be some")
	require.Zero(t, net.FetchCount("c1"))

	require.False(t, loadOlder(t, e, chats["c1"]))
	require.True(t, nothingOlder(t, e, chats["c1"]))
	require.False(t, nothingOlder(t, e, chats["c2"]))
	require.Equal(t, 1, net.FetchCount("c1"))

	_, err := e.NothingOlder(ctx, "!nope:local")
	require.ErrorIs(t, err, ErrUnknownChat)
}

// A plain chat loads older messages from a stored one: without any there is
// nothing to load, until a message comes. An encrypted chat needs none.
func TestNothingOlderInAnEmptyChat(t *testing.T) {
	e, net, chatID := emptyChat(t, table.ONE_TO_ONE)
	require.True(t, nothingOlder(t, e, chatID))
	net.Deliver("c1", "m1", "bob", "hi")
	require.False(t, nothingOlder(t, e, chatID))

	e, _, chatID = emptyChat(t, table.ENCRYPTED_OVER_WA_ONE_TO_ONE)
	require.False(t, nothingOlder(t, e, chatID))
}

func TestLoadOlderIsPaced(t *testing.T) {
	e, net, chats := withChats(t, "c1", "c2")
	var wg sync.WaitGroup
	errs := make(chan error, 2)
	for _, chatID := range chats {
		wg.Go(func() {
			_, err := e.LoadOlder(ctx, chatID)
			errs <- err
		})
	}
	wg.Wait()
	require.NoError(t, <-errs)
	require.NoError(t, <-errs)
	times := net.FetchTimes()
	require.Len(t, times, 2)
	require.GreaterOrEqual(t, times[1].Sub(times[0]), time.Second)
}

func TestLoadOlderUnknownChat(t *testing.T) {
	e, _, _ := withChats(t)
	_, err := e.LoadOlder(ctx, "!nope:local")
	require.ErrorIs(t, err, ErrUnknownChat)
}

// A queue pass that already holds the row writes it back with its own values.
// The network's own queued fetches use the same queue.
func TestLoadOlderSurvivesQueueOverwrite(t *testing.T) {
	e, net, chats := withChats(t, "c1", "c2")
	release := net.HoldFetches("c1")
	defer release()
	ahead, err := e.br.GetPortalByMXID(ctx, id.RoomID(chats["c1"]))
	require.NoError(t, err)
	first := task(t, e, "c1")
	first.BatchCount, first.NextDispatchMinTS = -1, database.BackfillNextDispatchNever
	require.NoError(t, e.br.DB.BackfillTask.Upsert(ctx, first))
	e.br.WakeupBackfillQueue(&bridgev2.ManualBackfill{Source: e.br.GetCachedUserLoginByID("self"), Portal: ahead})
	require.Eventually(t, func() bool { return net.FetchCount("c1") == 1 }, 5*time.Second, 10*time.Millisecond)

	errs := make(chan error, 1)
	go func() {
		_, err := e.LoadOlder(ctx, chats["c2"])
		errs <- err
	}()
	time.Sleep(300 * time.Millisecond) // c2 now waits behind c1.
	overwritten := task(t, e, "c2")
	overwritten.BatchCount = 0
	require.NoError(t, e.br.DB.BackfillTask.Upsert(ctx, overwritten))
	release()
	require.NoError(t, <-errs)
	require.Equal(t, 1, net.FetchCount("c2"))
}

// emptyChat opens a logged-in engine with one chat that has no message.
func emptyChat(t *testing.T, threadType table.ThreadType) (*Engine, *fakenet.Network, string) {
	t.Helper()
	e, net, _ := withChats(t)
	net.DeliverEmptyChat("c1", threadType)
	return e, net, onlyChat(t, e).ID
}

// Without a stored message the network answers with nothing, and that would
// mark the history as complete for good.
func TestEmptyPlainChatIsNotMarkedComplete(t *testing.T) {
	e, net, chatID := emptyChat(t, table.ONE_TO_ONE)
	_, err := e.LoadOlder(ctx, chatID)
	require.ErrorIs(t, err, ErrNothingStored)
	require.Zero(t, net.FetchCount("c1"))

	net.Deliver("c1", "m1", "bob", "hi")
	require.False(t, loadOlder(t, e, chatID))
	require.Equal(t, 1, net.FetchCount("c1"))
}

func TestEmptyEncryptedChatLoads(t *testing.T) {
	e, net, chatID := emptyChat(t, table.ENCRYPTED_OVER_WA_ONE_TO_ONE)
	require.False(t, loadOlder(t, e, chatID))
	require.Equal(t, 1, net.FetchCount("c1"))
}

// awaitingHistory is a network whose history has not come from the phone yet.
type awaitingHistory struct {
	*fakenet.Network
	pending bool
}

func (n *awaitingHistory) HistoryPending() bool { return n.pending }

// Asking then would find nothing, and the bridge would take that for the start
// of the chat for good.
func TestLoadOlderWaitsForTheHistoryFromThePhone(t *testing.T) {
	e, net, chats := withChats(t, "c1")
	waiting := &awaitingHistory{Network: net, pending: true}
	e.cfg.Network = waiting
	atStart, err := e.LoadOlder(ctx, chats["c1"])
	require.ErrorIs(t, err, ErrHistoryPending)
	require.False(t, atStart)
	require.Zero(t, net.FetchCount("c1"))
	require.False(t, nothingOlder(t, e, chats["c1"]))

	waiting.pending = false
	require.False(t, loadOlder(t, e, chats["c1"]))
	require.Equal(t, 1, net.FetchCount("c1"))
}
