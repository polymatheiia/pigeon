package core

import (
	"context"
	"errors"
	"fmt"
	"time"

	"maunium.net/go/mautrix/bridgev2"
)

// Asking for pairing codes often is what an automated client does, and each ask
// reaches the network: at most pairingLimit in pairingWindow, and not two within
// pairingGap, however often the app restarts.
const (
	pairingsFile  = "pairings"
	pairingLimit  = 3
	pairingWindow = time.Hour
	pairingGap    = 60 * time.Second
	// pairingWait is how long the code can be entered on the phone.
	pairingWait = 5 * time.Minute
)

// ErrPairingLimit means a pairing code was asked for too often. The error says
// when to try again.
var ErrPairingLimit = errors.New("too many pairing attempts: try again later")

// reservePairing records a request for a code, or says when there is room.
func (e *Engine) reservePairing() error {
	retry, err := reserveSlot(e.cfg.DataDir, pairingsFile, pairingWindow, pairingLimit, pairingGap, e.now())
	if err != nil {
		return err
	}
	return limitError(ErrPairingLimit, retry)
}

// limitError says when to try again, or returns nil for the zero time.
func limitError(limit error, retry time.Time) error {
	if retry.IsZero() {
		return nil
	}
	// Rounded up: a minute too early would be refused again.
	shown := retry.Truncate(time.Minute)
	if shown.Before(retry) {
		shown = shown.Add(time.Minute)
	}
	return fmt.Errorf("%w after %s", limit, shown.Local().Format("15:04"))
}

// WaitLogin waits for the owner to enter the code that the current
// display_and_wait step shows, for at most Config.PairingWait. When it fails or
// runs out, the login is dropped and the network told. A wrong or expired code
// says nothing about the account, so only an account error halts.
func (e *Engine) WaitLogin(ctx context.Context) (Step, error) {
	br, done, err := e.beginLogin()
	if err != nil {
		return Step{}, err
	}
	defer done()
	process, ok := e.login.process.(bridgev2.LoginProcessDisplayAndWait)
	if !ok || e.login.br != br || e.login.step.Type != string(bridgev2.LoginStepTypeDisplayAndWait) {
		return Step{}, errors.New("no code is expected now")
	}
	ctx, ended := e.cancellable(e.log.WithContext(ctx))
	defer ended()
	ctx, cancel := context.WithTimeout(ctx, e.cfg.PairingWait)
	defer cancel()
	next, err := process.Wait(ctx)
	if err != nil {
		err = e.loginFailed("Waiting for the code failed", err)
		// The network's refusal of another account, without what was wrapped around it.
		if errors.Is(err, ErrOtherAccount) && !errors.Is(err, ErrHalted) {
			err = ErrOtherAccount
		}
		return Step{}, cancelledOr(ctx, err)
	}
	// The login is saved and connected.
	if next.Type == bridgev2.LoginStepTypeComplete {
		if err = e.refuseOtherScan(ctx, next); err != nil {
			e.dropLogin()
			return Step{}, err
		}
		if err = e.loggedInAgain(); err != nil {
			e.dropLogin()
			return Step{}, err
		}
	}
	step, err := e.nextStep(next)
	if err == nil && step.Type == string(bridgev2.LoginStepTypeComplete) {
		// The network connected the new login itself.
		if err = recordConnect(e.cfg.DataDir, e.cfg.ConnectWindow, time.Now()); err != nil {
			e.log.Err(err).Msg("Cannot record the connect")
			e.haltUntilRestart("connects-unrecorded")
		}
	}
	return step, err
}
