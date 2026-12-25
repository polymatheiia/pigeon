//go:build signal

package signal

import (
	"sync"

	"github.com/rs/zerolog"
	"go.mau.fi/mautrix-signal/pkg/connector"
	"go.mau.fi/mautrix-signal/pkg/signalid"
	"maunium.net/go/mautrix/bridgev2"

	"pigeon/engine/core"
)

// The phone hands the history over once, after the device is linked. Upstream
// waits for it in the background, up to an hour, and only logs how it went: its
// lines are what says so here. A test holds them against upstream's source.
var historyLines = map[string]string{
	"Fetching transfer archive before syncing chats":        core.HistoryPending,
	"Transfer archive fetched and processed, syncing chats": core.HistoryDone,
	// Upstream gives up on these for good.
	"Transfer archive wasn't uploaded in time, giving up": core.HistoryNone,
	"Transfer archive request was rejected":               core.HistoryNone,
	// These it tries again at the next connect.
	"Failed to request transfer archive":           core.HistoryFailed,
	"Failed to fetch and process transfer archive": core.HistoryFailed,
	"Failed to get chats from backup store":        core.HistoryFailed,
}

type history struct {
	mu    sync.Mutex
	state string // guarded by mu
	load  int    // guarded by mu: which load of the login is followed
	tell  func(state string)
}

// HistoryState says how the hand over goes. See core.HistoryNetwork.
func (n *Network) HistoryState() string {
	n.history.mu.Lock()
	defer n.history.mu.Unlock()
	return n.history.state
}

// SetOnHistory sets what is told of a new state. The engine calls it for each
// new bridge, which has no login loaded yet: what was known of the last goes.
func (n *Network) SetOnHistory(tell func(state string)) {
	n.history.mu.Lock()
	defer n.history.mu.Unlock()
	n.history.tell = tell
	n.history.state = ""
	n.history.load++
}

// watchHistory takes the state of a login that is loaded, before it connects,
// and follows upstream's log from there. The wait of an earlier load can still
// log while it ends: that is not listened to.
func (n *Network) watchHistory(login *bridgev2.UserLogin, client *connector.SignalClient) {
	state := ""
	meta, ok := login.Metadata.(*signalid.UserLoginMetadata)
	switch {
	case ok && meta.ChatsSynced:
		state = core.HistoryDone
	case client.Client.Store.EphemeralBackupKey != nil:
		state = core.HistoryPending
	}
	n.history.mu.Lock()
	n.history.load++
	load := n.history.load
	n.history.state = state
	n.history.mu.Unlock()
	login.Log = login.Log.Hook(zerolog.HookFunc(func(_ *zerolog.Event, _ zerolog.Level, message string) {
		state, ok := historyLines[message]
		if !ok {
			return
		}
		n.history.mu.Lock()
		news := load == n.history.load
		if news {
			n.history.state = state
		}
		tell := n.history.tell
		n.history.mu.Unlock()
		// Outside the lock: the listener is the app's.
		if news && tell != nil {
			tell(state)
		}
	}))
}
