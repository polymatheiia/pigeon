package core

import (
	"context"
	"errors"

	"maunium.net/go/mautrix/bridgev2"

	"pigeon/engine/localmatrix"
)

// Some networks' older messages are handed over once by the phone, some time
// after the login. These are the states of that, as HistoryState returns them
// and as the status of a "history" event.
const (
	// HistoryPending: still to come.
	HistoryPending = "pending"
	// HistoryDone: on this phone.
	HistoryDone = "done"
	// HistoryFailed: it did not come. RetryHistory tries again, and so does the
	// next start.
	HistoryFailed = "failed"
	// HistoryNone: the phone sends none, and none will come.
	HistoryNone = "none"
)

// HistoryNetwork is a network with such a hand over.
type HistoryNetwork interface {
	// HistoryState is one of the states above, or "" with nothing to hand over.
	HistoryState() string
	// SetOnHistory sets what is told of a new state. Set it before the bridge
	// starts.
	SetOnHistory(func(state string))
}

// ErrHistoryPending means the older messages are not here yet: ask again later.
var ErrHistoryPending = errors.New("the older messages are still coming from your phone: try again later")

// HistoryState says how the hand over goes: "" on a network without one, and
// with nothing to hand over.
func (e *Engine) HistoryState() string {
	if network, ok := e.cfg.Network.(HistoryNetwork); ok {
		return network.HistoryState()
	}
	return ""
}

// historyWaits says that asking for older messages now would miss some.
func (e *Engine) historyWaits() bool {
	state := e.HistoryState()
	return state == HistoryPending || state == HistoryFailed
}

func (e *Engine) historyChanged(state string) {
	// The wait also ends with an error when the engine itself ends it, by a stop
	// or a log out: that is no news.
	e.mu.Lock()
	ending := e.haltCode != "" || e.leaving
	e.mu.Unlock()
	if ending || e.stopping.Load() {
		return
	}
	e.sink(localmatrix.Event{Type: "history", Status: state})
}

// RetryHistory waits for the history again after it failed, and does nothing
// otherwise. The network starts that wait only when it connects, so this
// connects anew, as Reconnect does, with the same limit on connects.
func (e *Engine) RetryHistory() error {
	e.restarting.Lock()
	defer e.restarting.Unlock()
	if _, err := e.connected(); err != nil {
		return err
	}
	if e.HistoryState() != HistoryFailed {
		return nil
	}
	e.mu.Lock()
	stop := e.stopBridge
	e.mu.Unlock()
	stop()
	var br *bridgev2.Bridge
	var matrix *localmatrix.Connector
	err := e.finishLogOut(context.Background())
	if err == nil {
		br, matrix, err = e.newBridge(context.Background())
	}
	if err == nil {
		e.mu.Lock()
		e.br, e.mx = br, matrix
		e.mu.Unlock()
		err = e.start()
	}
	// A warning that came meanwhile stays.
	if err != nil && !errors.Is(err, ErrHalted) {
		e.haltUntilRestart("start-failed")
	}
	return err
}
