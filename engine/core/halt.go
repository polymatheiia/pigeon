package core

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"

	"maunium.net/go/mautrix/bridgev2"

	"pigeon/engine/localmatrix"
)

const (
	haltFile           = "halted"
	resumeConfirmation = "I checked the account"
)

// haltWriteRetry is how long to wait before writing an unwritten halt again.
const haltWriteRetry = 5 * time.Second

// answerTimeout is how long a halt found in the log waits for the answer of the
// send that it is about.
const answerTimeout = time.Second

// ErrHalted means the engine stopped because of an account warning. Stored
// chats stay readable; Resume starts it again.
var ErrHalted = errors.New("stopped after an account warning")

// ErrStopped means the engine stopped for a reason that says nothing about the
// account. Reconnect starts it again. It is a halt: errors.Is matches ErrHalted.
var ErrStopped error = stoppedError{}

type stoppedError struct{}

func (stoppedError) Error() string        { return "stopped, tap Reconnect" }
func (stoppedError) Is(target error) bool { return target == ErrHalted }

// ErrStarting means the engine has not finished connecting.
var ErrStarting = errors.New("still connecting")

// Halted reports whether the engine stopped, and why.
func (e *Engine) Halted() (bool, string) {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.haltCode != "", e.haltCode
}

// bridge is the way to everything that can reach the network.
func (e *Engine) bridge() (*bridgev2.Bridge, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	// Not on every call: a try is two fsyncs, made under e.mu that the app's polls need too.
	if now := e.now(); e.haltUnwritten && e.haltCode != "" && !e.haltInMemory && now.Sub(e.haltWriteTried) >= haltWriteRetry {
		e.haltWriteTried = now
		if writeHalt(e.cfg.DataDir, e.haltCode) == nil {
			e.haltUnwritten = false
		}
	}
	switch {
	case e.leaving:
		return nil, ErrLeaving
	case e.haltCode == "":
		return e.br, nil
	case e.haltInMemory:
		return nil, ErrStopped
	default:
		return nil, ErrHalted
	}
}

// Started is closed once the engine is no longer connecting.
func (e *Engine) Started() <-chan struct{} {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.started
}

// connected is the way to everything that needs the connection.
func (e *Engine) connected() (*bridgev2.Bridge, error) {
	br, err := e.bridge()
	if err != nil {
		return nil, err
	}
	select {
	case <-e.Started():
		return br, nil
	default:
		return nil, ErrStarting
	}
}

func (e *Engine) haltIfAccountError(err error) {
	for _, account := range e.accountErrors() {
		if errors.Is(err, account.Err) {
			e.halt(account.Code)
			return
		}
	}
}

// haltIfSendWarning is for errors of outgoing messages. A refusal of a message
// can be the only sign of a restriction.
func (e *Engine) haltIfSendWarning(err error) {
	e.haltIfAccountError(err)
	if e.rejectedSend(err) {
		// The account reason above stays, if there was one.
		e.halt("send-rejected")
	}
}

// haltIfAccountLog is for the errors that are only logged, except those that
// the network also logs for harmless things. eventID is the event that the line is
// about: a send is logged before it is answered.
func (e *Engine) haltIfAccountLog(text, eventID string) {
	if e.isLeaving() {
		return
	}
	for _, account := range e.accountErrors() {
		if !account.NotInLogs && strings.Contains(text, account.Err.Error()) {
			e.stopFor(account.Code, true, eventID)
			return
		}
	}
}

// onEvent passes events on to the app and stops on a broken login.
func (e *Engine) onEvent(evt localmatrix.Event) {
	if evt.Type == "state" && e.isLeaving() {
		return
	}
	e.sink(evt)
	if evt.Type != "state" {
		return
	}
	switch code, record, halt := e.stateHalt(evt); {
	case !halt:
	case record:
		e.halt(code)
	default:
		e.haltUntilRestart(code)
	}
}

// halt records the reason on disk before anything else, so that a restart stays
// stopped.
func (e *Engine) halt(code string) { e.stopFor(code, true, "") }

// haltUntilRestart stops without a record.
func (e *Engine) haltUntilRestart(code string) { e.stopFor(code, false, "") }

// stopFor stops the bridge in the background: it is called from inside its
// callbacks. A recorded reason replaces one that is only in memory. sending is a
// message whose answer the stop waits for a moment, or empty.
func (e *Engine) stopFor(code string, record bool, sending string) {
	e.mu.Lock()
	if e.leaving {
		e.mu.Unlock()
		return
	}
	if e.relogin {
		// Back to the halt that the login was to end, unless there is a new warning:
		// after a temporary one, Reconnect would connect the old login.
		if !record {
			code, record = e.haltCode, true
		}
		e.relogin = false
	} else if e.haltCode != "" && !(record && e.haltInMemory) {
		e.mu.Unlock()
		return
	}
	var writeErr error
	if record {
		writeErr = writeHalt(e.cfg.DataDir, code)
	}
	e.haltCode, e.haltInMemory = code, !record
	// Stopped for the account, but not on disk yet: written again when the disk allows.
	e.haltUnwritten = writeErr != nil
	stop := e.stopBridge
	e.mu.Unlock()
	// At once, and without waiting: the caller may be inside a download.
	cause := ErrHalted
	if !record {
		cause = ErrStopped
	}
	e.cancelFetches(cause)
	if writeErr != nil {
		e.log.Err(writeErr).Msg("Failed to record the halt")
	}
	e.log.Warn().Str("code", code).Msg("Halting")
	e.sink(localmatrix.Event{Type: "state", Status: "halted", Detail: code})
	go func() {
		e.awaitAnswer(sending)
		stop()
	}()
}

// awaitAnswer waits until a message is no longer being sent, for answerTimeout at
// most. The bridge drops the answer of a send once it is stopped.
func (e *Engine) awaitAnswer(messageID string) {
	if messageID == "" {
		return
	}
	for deadline := time.Now().Add(answerTimeout); time.Now().Before(deadline); time.Sleep(10 * time.Millisecond) {
		m, found, err := e.st.Message(context.Background(), messageID)
		if err != nil || !found || m.Status != "pending" {
			return
		}
	}
}

// settleSends marks what the stopped bridge left without an answer.
func (e *Engine) settleSends() {
	settled, err := e.st.SettlePending(context.Background())
	if err != nil {
		e.log.Err(err).Msg("Failed to settle pending messages")
		return
	}
	for _, m := range settled {
		e.sink(localmatrix.Event{Type: "send_status", ChatID: m.ChatID, MessageID: m.ID, Status: "unknown"})
	}
}

// Resume starts a halted engine again, after the owner has looked at the
// account.
func (e *Engine) Resume(confirm string) error {
	if confirm != resumeConfirmation {
		return fmt.Errorf("resume needs the confirmation %q", resumeConfirmation)
	}
	e.restarting.Lock()
	defer e.restarting.Unlock()
	e.mu.Lock()
	code, temporary := e.haltCode, e.haltInMemory
	e.mu.Unlock()
	if code == "" {
		return nil
	}
	return e.restart(temporary)
}

// Reconnectable reports whether the engine stopped only until a restart, so that
// Reconnect can start it again.
func (e *Engine) Reconnectable() bool {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.haltCode != "" && e.haltInMemory
}

// Reconnect connects once more after a stop that says nothing about the account.
// After an account warning it returns ErrHalted. A running engine is left alone.
func (e *Engine) Reconnect() error {
	e.restarting.Lock()
	defer e.restarting.Unlock()
	e.mu.Lock()
	code, temporary := e.haltCode, e.haltInMemory
	e.mu.Unlock()
	switch {
	case code == "":
		return nil
	case !temporary:
		return ErrHalted
	}
	return e.restart(true)
}

// restart replaces the stopped bridge and connects. temporary says that the halt
// it ends was only in memory. The caller holds restarting.
func (e *Engine) restart(temporary bool) error {
	e.mu.Lock()
	stop := e.stopBridge
	e.mu.Unlock()
	stop()
	if err := e.finishLogOut(context.Background()); err != nil {
		return err
	}
	br, matrix, err := e.newBridge(context.Background())
	if err != nil {
		return err
	}
	if err = e.clearHalt(br, matrix, temporary); err != nil {
		return err
	}
	if err = e.start(); err != nil && !errors.Is(err, ErrHalted) {
		// Otherwise it would look like running with nothing connected.
		e.haltUntilRestart("start-failed")
	}
	return err
}

// clearHalt installs br and lifts the halt, in one step so that no warning is
// lost in between.
func (e *Engine) clearHalt(br *bridgev2.Bridge, matrix *localmatrix.Connector, temporary bool) error {
	e.mu.Lock()
	defer e.mu.Unlock()
	// A recorded warning replaced the temporary halt while the bridge stopped.
	if temporary && !e.haltInMemory {
		return ErrHalted
	}
	if !temporary {
		err := os.Remove(filepath.Join(e.cfg.DataDir, haltFile))
		if err != nil && !errors.Is(err, fs.ErrNotExist) {
			return fmt.Errorf("remove halt record: %w", err)
		}
	}
	e.br, e.mx, e.haltCode, e.haltInMemory, e.haltUnwritten, e.relogin = br, matrix, "", false, false, false
	return nil
}

// start runs the current bridge, unless it is halted. For logging in again it
// connects no login. It does not wait for the
// network, which may keep retrying for half an hour, nor for room to connect:
// stopBridge cancels both, and stops the bridge only once that is done, so
// nothing connects after the stop.
func (e *Engine) start() error {
	e.mu.Lock()
	relogin := e.relogin
	if e.haltCode != "" && !relogin {
		e.mu.Unlock()
		return ErrHalted
	}
	br := e.br
	ctx, cancel := context.WithCancel(br.Log.WithContext(context.Background()))
	started := make(chan struct{})
	e.started = started
	var listing sync.WaitGroup
	if e.cfg.Profile.TakeMissed && br.Config.Backfill.MaxInitialMessages == 0 {
		listing.Go(func() { e.takeMissedOnceListed(ctx, br) })
	}
	e.stopping.Store(false)
	e.stopBridge = sync.OnceFunc(func() {
		e.stopping.Store(true)
		cancel()
		<-started
		listing.Wait()
		// A download uses the bridge's database and connection.
		e.stopFetches()
		br.Stop()
		e.settleSends()
	})
	e.mu.Unlock()
	// The two halves of br.Start, so that only the connecting is left behind.
	err := br.StartConnectors(ctx)
	var users []*bridgev2.User
	if err == nil && !relogin {
		users, err = br.GetUsersToStart(ctx)
	}
	var until time.Time
	// Only a connect with a login reaches the account.
	if err == nil && slices.ContainsFunc(users, func(u *bridgev2.User) bool { return len(u.GetUserLogins()) > 0 }) {
		until, err = reserveConnect(e.cfg.DataDir, e.cfg.ConnectWindow, time.Now())
	}
	if err != nil {
		close(started)
		return fmt.Errorf("start bridge: %w", err)
	}
	if !until.IsZero() {
		e.setWaiting(until)
		e.announceWaiting()
	}
	go func() {
		defer close(started)
		if e.waitForConnect(ctx, until) && ctx.Err() == nil {
			br.StartLoginsForUsers(ctx, users)
			go br.PostStart(ctx)
		}
	}()
	return nil
}

func readHalt(dataDir string) (string, error) {
	data, err := os.ReadFile(filepath.Join(dataDir, haltFile))
	if errors.Is(err, fs.ErrNotExist) {
		return "", nil
	} else if err != nil {
		return "", fmt.Errorf("read halt record: %w", err)
	}
	// Even an empty record means halted.
	return cmp.Or(string(data), "unknown"), nil
}

func writeHalt(dataDir, code string) error {
	return writeDurably(dataDir, haltFile, []byte(code))
}
