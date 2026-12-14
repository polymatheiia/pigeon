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

	"go.mau.fi/mautrix-meta/pkg/connector"
	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"
	"go.mau.fi/whatsmeow"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/status"

	"unifiedmessenger/engine/localmatrix"
)

const (
	haltFile           = "halted"
	resumeConfirmation = "I checked the account"
)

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

// accountErrors are the errors after which nothing more may be sent to Meta.
var accountErrors = []struct {
	err  error
	code string
}{
	{httpclient.ErrCheckpointRequired, "checkpoint"},
	{httpclient.ErrChallengeRequired, "challenge"},
	{httpclient.ErrConsentRequired, "consent"},
	{httpclient.ErrAccountSuspended, "suspended"},
	{httpclient.ErrTokenInvalidated, "logged-out"},
	{httpclient.ErrRateLimited, "rate-limited"},
	{whatsmeow.ErrIQRateOverLimit, "rate-limited"},
}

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
	switch {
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
	for _, account := range accountErrors {
		if errors.Is(err, account.err) {
			e.halt(account.code)
			return
		}
	}
}

// haltIfSendWarning is for errors of outgoing messages. A refusal of a message
// can be the only sign of a restriction.
func (e *Engine) haltIfSendWarning(err error) {
	e.haltIfAccountError(err)
	if errors.Is(err, connector.ErrServerRejectedMessage.InternalError) || errors.Is(err, whatsmeow.ErrServerReturnedError) {
		// The account reason above stays, if there was one.
		e.halt("send-rejected")
	}
}

// haltIfAccountLog is for the errors that are only logged.
func (e *Engine) haltIfAccountLog(text string) {
	for _, account := range accountErrors {
		if strings.Contains(text, account.err.Error()) {
			e.halt(account.code)
			return
		}
	}
}

// onEvent passes events on to the app and stops on a broken login.
func (e *Engine) onEvent(evt localmatrix.Event) {
	e.sink(evt)
	if evt.Type != "state" {
		return
	}
	// The encrypted side's warnings are shown on whatever status the other side
	// has.
	encrypted := evt.Detail == string(connector.WAPermanentError) || evt.Detail == string(connector.WACATError)
	broken := evt.Status == string(status.StateBadCredentials) || evt.Status == string(status.StateUnknownError)
	switch {
	case !encrypted && !broken:
	case evt.Detail == string(connector.MetaConnectError) && isTransportFailure(evt.GoError):
		e.haltUntilRestart(evt.Detail)
	default:
		e.halt(cmp.Or(evt.Detail, evt.Status))
	}
}

// isTransportFailure tells a connect error that says nothing about the account,
// such as being offline, from one that may.
func isTransportFailure(goError string) bool {
	return goError == "" ||
		// Our own stop.
		strings.Contains(goError, context.Canceled.Error()) ||
		strings.Contains(goError, httpclient.ErrRequestFailed.Error()) ||
		strings.Contains(goError, httpclient.ErrResponseReadFailed.Error()) ||
		strings.Contains(goError, httpclient.ErrUnexpectedError.Error()+" 5")
}

// halt records the reason on disk before anything else, so that a restart stays
// stopped.
func (e *Engine) halt(code string) { e.stopFor(code, true) }

// haltUntilRestart stops without a record.
func (e *Engine) haltUntilRestart(code string) { e.stopFor(code, false) }

// stopFor stops the bridge in the background: it is called from inside its
// callbacks. A recorded reason replaces one that is only in memory.
func (e *Engine) stopFor(code string, record bool) {
	e.mu.Lock()
	if e.haltCode != "" && !(record && e.haltInMemory) {
		e.mu.Unlock()
		return
	}
	var writeErr error
	if record {
		writeErr = writeHalt(e.cfg.DataDir, code)
	}
	e.haltCode, e.haltInMemory = code, !record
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
	go stop()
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
	br, err := e.newBridge(context.Background())
	if err != nil {
		return err
	}
	if err = e.clearHalt(br, temporary); err != nil {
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
func (e *Engine) clearHalt(br *bridgev2.Bridge, temporary bool) error {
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
	e.br, e.haltCode, e.haltInMemory = br, "", false
	return nil
}

// start runs the current bridge, unless it is halted. It does not wait for the
// network, which may keep retrying for half an hour, nor for room to connect:
// stopBridge cancels both, and stops the bridge only once that is done, so
// nothing connects after the stop.
func (e *Engine) start() error {
	e.mu.Lock()
	if e.haltCode != "" {
		e.mu.Unlock()
		return ErrHalted
	}
	br := e.br
	ctx, cancel := context.WithCancel(br.Log.WithContext(context.Background()))
	started := make(chan struct{})
	e.started = started
	e.stopBridge = sync.OnceFunc(func() {
		cancel()
		<-started
		// A download uses the bridge's database and connection.
		e.stopFetches()
		br.Stop()
	})
	e.mu.Unlock()
	// The two halves of br.Start, so that only the connecting is left behind.
	err := br.StartConnectors(ctx)
	var users []*bridgev2.User
	if err == nil {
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
