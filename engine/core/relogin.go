package core

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"

	"go.mau.fi/mautrix-meta/pkg/connector"
	"go.mau.fi/mautrix-meta/pkg/messagix/cookies"
	"go.mau.fi/mautrix-meta/pkg/messagix/loginerrors"
	"go.mau.fi/mautrix-meta/pkg/metaid"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"

	"pigeon/engine/localmatrix"
)

// ErrOtherAccount means the cookies are of another account than the stored
// chats. They did not reach the network.
var ErrOtherAccount = errors.New("this is another account: log in with the one you used here before")

// What has to happen before a login can end a halt.
const (
	NeedsLogin = "login" // only the login
	needsCheck = "check" // the owner looks at the account first
)

// logInAgain are the recorded halts that a new login can end, on any network:
// what only one network says is in its Profile. A suspension, a slowdown or a
// refused message is not about the login.
var logInAgain = map[string]string{
	"logged-out":                                NeedsLogin,
	string(connector.MetaCookieRemoved):         NeedsLogin,
	string(connector.MetaRedirectedToLoginPage): NeedsLogin,
	string(connector.MetaNotLoggedIn):           NeedsLogin,
	loginerrors.TokenInvalidated.ErrCode:        NeedsLogin,

	"checkpoint":                           needsCheck,
	"challenge":                            needsCheck,
	"consent":                              needsCheck,
	string(connector.FBCheckpointRequired): needsCheck,
	string(connector.FBChallengeRequired):  needsCheck,
	string(connector.FBConsentRequired):    needsCheck,
	loginerrors.Checkpoint.ErrCode:         needsCheck,
	loginerrors.Challenge.ErrCode:          needsCheck,
	loginerrors.Consent.ErrCode:            needsCheck,
	// A login that failed is no dead end either.
	"login-failed":                      needsCheck,
	loginerrors.Unknown.ErrCode:         needsCheck,
	loginerrors.InboxLoadFailed.ErrCode: needsCheck,
}

// LogInAgainNeeds says what LogInAgain needs after a recorded halt: "login",
// "check" if the owner has to look at the account first, or "" if a login does
// not end it. It knows the codes of every network only; see
// Profile.LogInAgainNeeds.
func LogInAgainNeeds(code string) string { return logInAgain[code] }

// LogInAgainNeeds is LogInAgainNeeds with the network's own codes.
func (p *Profile) LogInAgainNeeds(code string) string {
	return cmp.Or(LogInAgainNeeds(code), p.LogInAgain[code])
}

// LogInAgain begins a login that ends a recorded halt, and keeps the stored
// chats. The old login is not connected. Until the network accepts the cookies
// the engine stays halted for everything else, and after a restart too. Calling
// it again starts the login over.
func (e *Engine) LogInAgain(ctx context.Context, confirm, flowID string) (Step, error) {
	if confirm != resumeConfirmation {
		return Step{}, fmt.Errorf("logging in again needs the confirmation %q", resumeConfirmation)
	}
	if err := e.openForLogin(); err != nil {
		return Step{}, err
	}
	return e.StartLogin(ctx, flowID)
}

// openForLogin replaces the stopped bridge by one on which only a login runs. An
// engine that is not halted, or already open for a login, is left alone.
func (e *Engine) openForLogin() error {
	e.restarting.Lock()
	defer e.restarting.Unlock()
	e.mu.Lock()
	code, temporary, open := e.haltCode, e.haltInMemory, e.relogin
	e.mu.Unlock()
	switch {
	case code == "" || open:
		return nil
	case temporary:
		return ErrStopped
	case e.cfg.Profile.LogInAgainNeeds(code) == "":
		return ErrHalted
	}
	err := e.replaceBridge(context.Background(), func(br *bridgev2.Bridge, matrix *localmatrix.Connector) error {
		e.mu.Lock()
		defer e.mu.Unlock()
		e.br, e.mx, e.relogin = br, matrix, true
		return nil
	})
	if err != nil {
		return err
	}
	if err = e.start(); err != nil {
		e.haltUntilRestart("start-failed")
	}
	return err
}

// loginBridge is bridge for the login calls, which also run while the owner logs
// in again.
func (e *Engine) loginBridge() (*bridgev2.Bridge, error) {
	e.mu.Lock()
	br, open := e.br, e.relogin
	e.mu.Unlock()
	if open {
		return br, nil
	}
	return e.bridge()
}

// loggingInAgain reports whether only a login runs.
func (e *Engine) loggingInAgain() bool {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.relogin
}

// loggedInAgain ends the halt that the login was for. A warning that came
// meanwhile stays.
func (e *Engine) loggedInAgain() error {
	e.mu.Lock()
	defer e.mu.Unlock()
	if !e.relogin {
		return nil
	}
	err := os.Remove(filepath.Join(e.cfg.DataDir, haltFile))
	if err != nil && !errors.Is(err, fs.ErrNotExist) {
		return fmt.Errorf("remove halt record: %w", err)
	}
	e.haltCode, e.haltUnwritten, e.relogin = "", false, false
	return nil
}

// checkSameAccount refuses what belongs to another account, cookies or a phone
// number, while logging in again: the network would add it as a second login.
func (e *Engine) checkSameAccount(ctx context.Context, br *bridgev2.Bridge, values map[string]string) error {
	if !e.loggingInAgain() {
		return nil
	}
	user, err := br.GetUserByMXID(ctx, owner)
	if err != nil {
		return fmt.Errorf("find user: %w", err)
	}
	// None: the login that failed was the first.
	isAccount := isAccountOf
	if p := e.cfg.Profile; p.IsAccountOf != nil {
		isAccount = p.IsAccountOf
	}
	if login := user.GetDefaultLogin(); login != nil && !isAccount(login.UserLogin, values) {
		return ErrOtherAccount
	}
	return nil
}

// isAccountOf compares the account ID in the cookies with the login's.
func isAccountOf(login *database.UserLogin, values map[string]string) bool {
	if id := values[string(cookies.FBCookieCUser)]; id != "" {
		return id == string(login.ID)
	}
	meta, ok := login.Metadata.(*metaid.UserLoginMetadata)
	return ok && meta.IGID != "" && values[string(cookies.IGCookieDSUserID)] == meta.IGID
}
