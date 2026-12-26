package core

import (
	"context"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"sync/atomic"
	"time"

	"maunium.net/go/mautrix/bridgev2"

	"pigeon/engine/localmatrix"
)

// lifecycle is the engine's bridge and what decides whether it runs. There is one
// bridge at a time, and a stopped one is never started again: replaceBridge
// builds another.
type lifecycle struct {
	mu       sync.Mutex // guards br, mx, haltCode, haltInMemory, relogin, leaving, stopBridge and started
	br       *bridgev2.Bridge
	mx       *localmatrix.Connector // br's
	haltCode string
	// haltInMemory means the halt is not on disk and ends with a restart.
	haltInMemory bool
	// relogin means that the halt stays, on disk too, but its bridge runs with no
	// login connected, for the owner to log in again.
	relogin bool
	// leaving means that the owner logs out: nothing uses the bridge, and what the
	// network says about the login ending is no warning.
	leaving      bool
	stopBridge   func()
	started      <-chan struct{} // closed once the bridge has connected or given up
	waitingUntil time.Time       // zero unless waiting for room to connect

	haltUnwritten  bool       // guarded by mu: the halt is recorded in memory only, its write failed
	haltWriteTried time.Time  // guarded by mu: when that write was last tried again
	restarting     sync.Mutex // held while a stopped bridge is replaced, and to close

	stopping atomic.Bool // the bridge is being stopped
}

// replaceBridge stops the bridge, finishes a log out and builds another bridge,
// which install puts in place. It does not start it: that, and what a failure
// means for the engine, differ between the callers. The caller holds restarting.
func (e *Engine) replaceBridge(ctx context.Context, install func(*bridgev2.Bridge, *localmatrix.Connector) error) error {
	e.mu.Lock()
	stop := e.stopBridge
	e.mu.Unlock()
	stop()
	if err := e.finishLogOut(ctx); err != nil {
		return err
	}
	br, matrix, err := e.newBridge(ctx)
	if err != nil {
		return err
	}
	return install(br, matrix)
}

// restart replaces the stopped bridge and connects. temporary says that the halt
// it ends was only in memory. The caller holds restarting.
func (e *Engine) restart(temporary bool) error {
	err := e.replaceBridge(context.Background(), func(br *bridgev2.Bridge, matrix *localmatrix.Connector) error {
		return e.clearHalt(br, matrix, temporary)
	})
	if err != nil {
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
