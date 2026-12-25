package core

import (
	"context"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"sync/atomic"
	"time"

	"github.com/rs/zerolog"

	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/status"

	"pigeon/engine/localmatrix"
	"pigeon/engine/store"
)

const (
	// leavingFile says that a log out began: whatever happens next, the data goes
	// before the bridge is built again.
	leavingFile        = "leaving"
	logOutConfirmation = "log out and delete the chats here"
)

// logOutTimeout is how long the network gets to end the session.
const logOutTimeout = 40 * time.Second

// ErrLeaving means the owner is logging out.
var ErrLeaving = errors.New("logging out")

// ErrBackupRuns means that a backup or a restore uses the chats now.
var ErrBackupRuns = errors.New("a backup is running: log out when it is done")

// LogOut ends the session on the network and removes the login, the chats and
// their files from this phone. The engine is then as before the first login.
//
// ended says that the network was asked to end the session and nothing went
// wrong. After a halt it is not asked, and the session stays in the account's
// list of devices until the owner removes it there. The data goes either way.
func (e *Engine) LogOut(ctx context.Context, confirm string) (ended bool, err error) {
	if confirm != logOutConfirmation {
		return false, fmt.Errorf("logging out needs the confirmation %q", logOutConfirmation)
	}
	if !e.backupMu.TryLock() {
		return false, ErrBackupRuns
	}
	defer e.backupMu.Unlock()
	if !e.login.mu.TryLock() {
		return false, ErrLoginBusy
	}
	defer e.login.mu.Unlock()
	e.restarting.Lock()
	defer e.restarting.Unlock()
	if err := os.WriteFile(filepath.Join(e.cfg.DataDir, leavingFile), nil, 0o600); err != nil {
		return false, fmt.Errorf("note the log out: %w", err)
	}
	e.mu.Lock()
	running := e.haltCode == ""
	select {
	case <-e.started:
	default:
		running = false
	}
	br, stop := e.br, e.stopBridge
	e.leaving = true
	e.mu.Unlock()
	defer func() {
		e.mu.Lock()
		e.leaving = false
		e.mu.Unlock()
		if err != nil {
			e.haltUntilRestart("start-failed")
		}
	}()

	e.dropLogin()
	e.cancelFetches(ErrLeaving)
	if running {
		ended = e.endSession(ctx, br)
	}
	stop()
	// The data goes.
	if err = e.finishLogOut(context.WithoutCancel(ctx)); err != nil {
		return ended, err
	}
	fresh, matrix, err := e.newBridge(context.WithoutCancel(ctx))
	if err != nil {
		return ended, err
	}
	if err = e.clearHalt(fresh, matrix, false); err != nil {
		return ended, err
	}
	if err = e.start(); err != nil {
		return ended, err
	}
	e.sink(localmatrix.Event{Type: "state", Status: "logged-out"})
	return ended, nil
}

// endSession asks the network to end the session. The connectors only log what
// goes wrong, to the logger of the context they are given: an error there counts,
// whatever else the engine logs meanwhile does not.
func (e *Engine) endSession(ctx context.Context, br *bridgev2.Bridge) bool {
	var failed atomic.Bool
	log := e.log.Hook(zerolog.HookFunc(func(_ *zerolog.Event, level zerolog.Level, _ string) {
		if level == zerolog.ErrorLevel {
			failed.Store(true)
		}
	}))
	ctx, cancel := context.WithTimeout(log.WithContext(ctx), logOutTimeout)
	defer cancel()
	login, err := defaultLogin(ctx, br)
	if err != nil {
		return false
	}
	connected := login.Client.IsLoggedIn()
	login.Delete(ctx, status.BridgeState{}, bridgev2.DeleteOpts{LogoutRemote: true, BlockingCleanup: true})
	return connected && !failed.Load() && ctx.Err() == nil
}

// isLeaving reports whether a log out runs.
func (e *Engine) isLeaving() bool {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.leaving
}

// finishLogOut removes the login, the chats and their files if a log out began
// here. The caller has no bridge running, and calls this before it builds one:
// one that was cut short, by the end of the process too, is finished by the next
// call.
func (e *Engine) finishLogOut(ctx context.Context) (err error) {
	defer func() {
		if err != nil {
			err = fmt.Errorf("finish the log out: %w", err)
		}
	}()
	note := filepath.Join(e.cfg.DataDir, leavingFile)
	if _, err := os.Stat(note); errors.Is(err, fs.ErrNotExist) {
		return nil
	} else if err != nil {
		return err
	}
	// The logins first: of all this they are what must not stay.
	if err := e.st.DropOthers(ctx); err != nil {
		return fmt.Errorf("remove the login: %w", err)
	}
	if _, err := e.st.ForgetNetwork(ctx, store.NetworkMessenger); err != nil {
		return err
	}
	// Every file: no message is left that could have one.
	for _, dir := range []string{mediaDir, "backup-tmp"} {
		if err := os.RemoveAll(filepath.Join(e.cfg.DataDir, dir)); err != nil {
			return fmt.Errorf("remove files: %w", err)
		}
	}
	e.removeTempFiles()
	e.receiptsMu.Lock()
	e.owed, e.receipted = nil, nil
	e.receiptsMu.Unlock()
	if err := os.Remove(filepath.Join(e.cfg.DataDir, haltFile)); err != nil && !errors.Is(err, fs.ErrNotExist) {
		return fmt.Errorf("remove halt record: %w", err)
	}
	e.mu.Lock()
	if !e.haltInMemory {
		e.haltCode, e.haltUnwritten = "", false
	}
	e.mu.Unlock()
	return os.Remove(note)
}

// ForgetNetwork removes who is who, and what was organised and scheduled, for a
// network that the app has logged out of. Messenger's own chats go with LogOut.
func (e *Engine) ForgetNetwork(ctx context.Context, network string) error {
	if store.Local(network) {
		return errors.New("log out of it instead")
	}
	return e.reg.forget(ctx, network)
}

func (r *Registry) forget(ctx context.Context, network string) error {
	r.mu.Lock()
	defer r.mu.Unlock()
	if _, err := r.st.ForgetNetwork(ctx, network); err != nil {
		return err
	}
	delete(r.told, network)
	for ref := range r.linked {
		if ref.Network == network {
			delete(r.linked, ref)
		}
	}
	return nil
}
