package core

import (
	"context"
	"fmt"

	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/bridgev2/status"
)

// A network whose login is a QR code that its own app scans (Profile.QRLogin).

func (e *Engine) qrLogin() bool { return e.cfg.Profile != nil && e.cfg.Profile.QRLogin }

// AccountExpecter is a network that can refuse the scan of another account than
// the one given, before anything connects. "" expects any.
type AccountExpecter interface {
	ExpectAccount(id networkid.UserLoginID)
}

func (e *Engine) expectAccount(id networkid.UserLoginID) {
	if network, ok := e.cfg.Network.(AccountExpecter); ok {
		network.ExpectAccount(id)
	}
}

// startQR takes one of the limited logins, and notes which account has to come
// back when logging in again.
func (e *Engine) startQR(ctx context.Context, br *bridgev2.Bridge) error {
	if !e.qrLogin() {
		return nil
	}
	e.login.linked = ""
	e.expectAccount("")
	if e.loggingInAgain() {
		user, err := br.GetUserByMXID(ctx, owner)
		if err != nil {
			return fmt.Errorf("find user: %w", err)
		}
		if login := user.GetDefaultLogin(); login != nil {
			e.login.linked = login.ID
			e.expectAccount(login.ID)
		}
	}
	return e.reservePairing()
}

// refuseOtherScan takes a login of another account off again, for a network that
// is no AccountExpecter: its code could not be checked before it was scanned.
func (e *Engine) refuseOtherScan(ctx context.Context, done *bridgev2.LoginStep) error {
	if !e.qrLogin() || e.login.linked == "" || done.CompleteParams == nil || done.CompleteParams.UserLoginID == e.login.linked {
		return nil
	}
	done.CompleteParams.UserLogin.Delete(ctx, status.BridgeState{},
		bridgev2.DeleteOpts{LogoutRemote: true, BlockingCleanup: true})
	return ErrOtherAccount
}

// convertStep is convertStep, which refuses a QR code: the phone cannot scan its
// own screen. A network with QRLogin needs a second screen, and the app says so.
func (e *Engine) convertStep(next *bridgev2.LoginStep) (Step, error) {
	params := next.DisplayAndWaitParams
	if !e.qrLogin() || next.Type != bridgev2.LoginStepTypeDisplayAndWait || params == nil || params.Type != bridgev2.LoginDisplayTypeQR {
		return convertStep(next)
	}
	return Step{Type: string(next.Type), ID: next.StepID, Instructions: next.Instructions.String(),
		Display: string(params.Type), DisplayData: params.Data}, nil
}
