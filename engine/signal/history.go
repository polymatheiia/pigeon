//go:build signal

package signal

import (
	"sync"

	"github.com/rs/zerolog"
	"go.mau.fi/mautrix-signal/pkg/connector"
	"go.mau.fi/mautrix-signal/pkg/signalid"
	"maunium.net/go/mautrix/bridgev2"
)

// The phone hands the history over once, after the device is linked. Upstream
// waits for it in the background, up to an hour, and only logs how it went: its
// lines are what says so here. A test holds them against upstream's source.
const (
	historyPending = "pending"
	historyDone    = "done"
)

var historyLines = map[string]string{
	"Fetching transfer archive before syncing chats":        historyPending,
	"Transfer archive fetched and processed, syncing chats": historyDone,
	"Transfer archive wasn't uploaded in time, giving up":   historyDone,
	"Transfer archive request was rejected":                 historyDone,
}

type history struct {
	mu    sync.Mutex
	state string // guarded by mu: "" with nothing to hand over
}

// HistoryPending says that the older messages are still to come.
func (n *Network) HistoryPending() bool {
	n.history.mu.Lock()
	defer n.history.mu.Unlock()
	return n.history.state == historyPending
}

func (n *Network) setHistory(state string) {
	n.history.mu.Lock()
	defer n.history.mu.Unlock()
	n.history.state = state
}

// watchHistory takes the state of a login that is loaded, before it connects,
// and follows upstream's log from there.
func (n *Network) watchHistory(login *bridgev2.UserLogin, client *connector.SignalClient) {
	meta, ok := login.Metadata.(*signalid.UserLoginMetadata)
	switch {
	case ok && meta.ChatsSynced:
		n.setHistory(historyDone)
	case client.Client.Store.EphemeralBackupKey != nil:
		n.setHistory(historyPending)
	default:
		n.setHistory("")
	}
	login.Log = login.Log.Hook(zerolog.HookFunc(func(_ *zerolog.Event, _ zerolog.Level, message string) {
		if state, ok := historyLines[message]; ok {
			n.setHistory(state)
		}
	}))
}
