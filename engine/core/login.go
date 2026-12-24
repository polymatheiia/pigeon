package core

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"

	"go.mau.fi/mautrix-meta/pkg/metaid"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/networkid"
)

// ErrAlreadyLoggedIn means there is a login, and there is only ever one.
var ErrAlreadyLoggedIn = errors.New("already logged in")

// ErrLoginCancelled means CancelLogin ended the step.
var ErrLoginCancelled = errors.New("the login was cancelled")

// ErrLoginBusy means the previous login step has not finished.
var ErrLoginBusy = errors.New("the previous login step is still running")

type Cookie struct {
	ID       string `json:"id"`
	Name     string `json:"name"`
	Domain   string `json:"domain"`
	Required bool   `json:"required"`
}

type Field struct {
	ID      string   `json:"id"`
	Name    string   `json:"name"`
	Type    string   `json:"type"`
	Pattern string   `json:"pattern"`
	Options []string `json:"options"`
}

// Step is what the app has to do next to log in. Type is "cookies",
// "user_input", "display_and_wait" or "complete".
type Step struct {
	Type         string `json:"type"`
	ID           string `json:"id"`
	Instructions string `json:"instructions"`
	// Set on cookies steps.
	URL               string   `json:"url"`
	UserAgent         string   `json:"userAgent"`
	WaitForURLPattern string   `json:"waitForURLPattern"`
	Cookies           []Cookie `json:"cookies"`
	// Set on user_input steps.
	Fields []Field `json:"fields"`
	// Set on display_and_wait steps: what to show, and the thing itself. Display
	// is "code", the code to enter on the phone, or "qr", the text of a QR code to
	// scan with it.
	Display     string `json:"display"`
	DisplayData string `json:"displayData"`
}

// loginState is the login being done. The network's steps after the cookies
// live only here, so they cannot be resumed after a restart.
type loginState struct {
	mu      sync.Mutex // held while a step runs
	br      *bridgev2.Bridge
	process bridgev2.LoginProcess
	step    Step
	// linked is the account that a QR login has to link again, "" for any.
	linked networkid.UserLoginID

	stopMu sync.Mutex
	stop   context.CancelCauseFunc // guarded by stopMu: ends the step that waits
}

var pinPattern = regexp.MustCompile(`^[0-9]{6}$`)

// StartLogin begins the only login.
func (e *Engine) StartLogin(ctx context.Context, flowID string) (Step, error) {
	br, done, err := e.beginLogin()
	if err != nil {
		return Step{}, err
	}
	defer done()
	user, err := br.GetUserByMXID(ctx, owner)
	if err != nil {
		return Step{}, fmt.Errorf("find user: %w", err)
	} else if user.GetDefaultLogin() != nil && !e.loggingInAgain() {
		return Step{}, ErrAlreadyLoggedIn
	}
	e.dropLogin()
	if err = e.startQR(ctx, br); err != nil {
		return Step{}, err
	}
	process, err := br.Network.CreateLogin(ctx, user, flowID)
	if err != nil {
		return Step{}, fmt.Errorf("create login: %w", err)
	}
	e.login.br, e.login.process = br, process
	return e.runLoginStep(ctx, process.Start)
}

// SubmitCookies hands over the cookies of the web login. userAgent is the one
// the web login used: the step's.
func (e *Engine) SubmitCookies(ctx context.Context, cookies map[string]string, userAgent string) (Step, error) {
	br, done, err := e.beginLogin()
	if err != nil {
		return Step{}, err
	}
	defer done()
	process, ok := e.login.process.(bridgev2.LoginProcessCookies)
	if !ok || e.login.br != br || e.login.step.Type != string(bridgev2.LoginStepTypeCookies) {
		return Step{}, errors.New("no cookies are expected now")
	}
	wanted := map[string]string{}
	var missing []string
	for _, cookie := range e.login.step.Cookies {
		if value := cookies[cookie.ID]; value != "" {
			wanted[cookie.ID] = value
		} else if cookie.Required {
			missing = append(missing, cookie.ID)
		}
	}
	if len(missing) > 0 {
		return Step{}, fmt.Errorf("missing cookies: %s", strings.Join(missing, ", "))
	}
	if err = e.checkSameAccount(ctx, br, wanted); err != nil {
		return Step{}, err
	}
	// The network stores the agent from here and does not send it anywhere.
	request := &http.Request{Header: http.Header{}}
	request.Header.Set("User-Agent", userAgent)
	ctx = context.WithValue(ctx, "fi.mau.provision.request", request)
	return e.runLoginStep(ctx, func(ctx context.Context) (*bridgev2.LoginStep, error) {
		next, err := process.SubmitCookies(ctx, wanted)
		if err == nil && next.Type != bridgev2.LoginStepTypeCookies {
			// The login is saved from here on, even if the PIN never comes.
			err = e.loggedInAgain()
		}
		return next, err
	})
}

// SubmitInput answers a user_input step.
func (e *Engine) SubmitInput(ctx context.Context, input map[string]string) (Step, error) {
	br, done, err := e.beginLogin()
	if err != nil {
		return Step{}, err
	}
	defer done()
	process, ok := e.login.process.(bridgev2.LoginProcessUserInput)
	if !ok || e.login.br != br || e.login.step.Type != string(bridgev2.LoginStepTypeUserInput) {
		return Step{}, errors.New("no input is expected now")
	}
	check := checkInput
	if p := e.cfg.Profile; p != nil && p.CheckInput != nil {
		check = p.CheckInput
	}
	if input, err = check(e.login.step, input); err != nil {
		return Step{}, err
	}
	// After the check, so that a mistake spends nothing, and before the network.
	if p := e.cfg.Profile; p != nil && p.CodeRequestStep != "" && e.login.step.ID == p.CodeRequestStep {
		if err = e.checkSameAccount(ctx, br, input); err != nil {
			return Step{}, err
		}
		if err = e.reservePairing(); err != nil {
			return Step{}, err
		}
	}
	return e.runLoginStep(ctx, func(ctx context.Context) (*bridgev2.LoginStep, error) {
		return process.SubmitUserInput(ctx, input)
	})
}

// checkInput keeps the network from reading a mistake as a choice: an empty PIN
// would finish the login without history. Its errors never repeat the input.
func checkInput(step Step, input map[string]string) (map[string]string, error) {
	if choice, ok := input["history"]; ok {
		if choice != "restore" && choice != "skip" {
			return nil, errors.New("choose restore or skip")
		}
		return map[string]string{"history": choice}, nil
	}
	if !slices.ContainsFunc(step.Fields, func(f Field) bool { return f.ID == "pin" }) {
		return nil, errors.New("choose restore or skip")
	}
	if !pinPattern.MatchString(input["pin"]) {
		return nil, errors.New("the PIN is 6 digits")
	}
	return map[string]string{"pin": input["pin"]}, nil
}

// HistorySetUp reports whether the login can load encrypted history.
func (e *Engine) HistorySetUp(ctx context.Context) (bool, error) {
	br, done, err := e.beginLogin()
	if err != nil {
		return false, err
	}
	defer done()
	user, err := br.GetUserByMXID(ctx, owner)
	if err != nil {
		return false, fmt.Errorf("find user: %w", err)
	}
	login := user.GetDefaultLogin()
	if login == nil {
		return false, nil
	}
	meta, ok := login.Metadata.(*metaid.UserLoginMetadata)
	return ok && meta.HistoryDevice != nil, nil
}

// beginLogin refuses a second call while one runs: a double tap on a PIN would
// spend two attempts.
func (e *Engine) beginLogin() (*bridgev2.Bridge, func(), error) {
	br, err := e.loginBridge()
	if err != nil {
		return nil, nil, err
	}
	if !e.login.mu.TryLock() {
		return nil, nil, ErrLoginBusy
	}
	return br, e.login.mu.Unlock, nil
}

func (e *Engine) dropLogin() {
	if e.login.process != nil {
		e.login.process.Cancel()
	}
	e.login.br, e.login.process, e.login.step = nil, nil, Step{}
}

// cancellable makes ctx one that CancelLogin ends, until the returned function
// is called. The caller holds login.mu.
func (e *Engine) cancellable(ctx context.Context) (context.Context, func()) {
	ctx, cancel := context.WithCancelCause(ctx)
	e.login.stopMu.Lock()
	defer e.login.stopMu.Unlock()
	e.login.stop = cancel
	return ctx, func() {
		e.login.stopMu.Lock()
		defer e.login.stopMu.Unlock()
		e.login.stop = nil
		cancel(nil)
	}
}

// cancelledOr is ErrLoginCancelled for the error of a step that CancelLogin
// ended, unless an account warning came with it.
func cancelledOr(ctx context.Context, err error) error {
	if context.Cause(ctx) == ErrLoginCancelled && !errors.Is(err, ErrHalted) {
		return ErrLoginCancelled
	}
	return err
}

// CancelLogin gives up a QR login, also one that waits for its code or for the
// scan, which would otherwise hold the login until that ends. Without a login it
// does nothing. The other networks' steps cannot be given up: see loginFailed.
func (e *Engine) CancelLogin() {
	if !e.qrLogin() {
		return
	}
	// A step that holds the login may not have said yet how to end it.
	for !e.login.mu.TryLock() {
		e.login.stopMu.Lock()
		if e.login.stop != nil {
			e.login.stop(ErrLoginCancelled)
		}
		e.login.stopMu.Unlock()
		time.Sleep(10 * time.Millisecond)
	}
	defer e.login.mu.Unlock()
	e.dropLogin()
}

// runLoginStep calls the network once. Any error it returns halts, except on a
// QR login.
func (e *Engine) runLoginStep(ctx context.Context, call func(context.Context) (*bridgev2.LoginStep, error)) (Step, error) {
	ctx, done := e.cancellable(ctx)
	defer done()
	next, err := call(e.log.WithContext(ctx))
	if err != nil {
		// A QR code that cannot be had, offline say, says nothing about the
		// account: only an account error halts, as while waiting for the scan.
		if e.qrLogin() {
			return Step{}, cancelledOr(ctx, e.loginFailed("Login failed", err))
		}
		e.dropLogin()
		e.haltLogin(err)
		// Which kind of halt it was.
		_, halted := e.bridge()
		return Step{}, fmt.Errorf("%w: %w", halted, err)
	}
	return e.nextStep(next)
}

// loginFailed drops the login after an error that halts only if it is about the
// account.
func (e *Engine) loginFailed(message string, err error) error {
	e.dropLogin()
	e.log.Err(err).Msg(message)
	e.haltIfAccountError(err)
	// Which kind of halt it was, if it was one. The one that a login was to end
	// is not news.
	if _, halted := e.loginBridge(); halted != nil {
		return fmt.Errorf("%w: %w", halted, err)
	}
	return err
}

// nextStep takes the network's answer to a login step.
func (e *Engine) nextStep(next *bridgev2.LoginStep) (Step, error) {
	// A warning that was only logged halts too.
	if _, err := e.loginBridge(); err != nil {
		e.dropLogin()
		return Step{}, err
	}
	step, err := e.convertStep(next)
	if p := e.cfg.Profile; err == nil && p != nil && step.Type == string(bridgev2.LoginStepTypeCookies) && step.UserAgent == "" {
		step.UserAgent = p.LoginUserAgent
	}
	if err != nil || step.Type == string(bridgev2.LoginStepTypeComplete) {
		e.dropLogin()
		return step, err
	}
	e.login.step = step
	return step, nil
}

func (e *Engine) haltLogin(err error) {
	e.log.Err(err).Msg("Login failed")
	e.haltIfAccountError(err)
	// Only the first halt counts, so this is for every other error.
	code := "login-failed"
	var respErr bridgev2.RespError
	if errors.As(err, &respErr) {
		code = respErr.ErrCode
	}
	// Being offline says nothing about the account.
	if isTransportFailure(err.Error()) {
		e.haltUntilRestart(code)
		return
	}
	e.halt(code)
}

func convertStep(next *bridgev2.LoginStep) (Step, error) {
	step := Step{Type: string(next.Type), ID: next.StepID, Instructions: next.Instructions.String()}
	switch {
	case next.Type == bridgev2.LoginStepTypeCookies && next.CookiesParams != nil:
		params := next.CookiesParams
		step.URL, step.UserAgent, step.WaitForURLPattern = params.URL, params.UserAgent, params.WaitForURLPattern
		for _, field := range params.Fields {
			for _, source := range field.Sources {
				if source.Type == bridgev2.LoginCookieTypeCookie {
					step.Cookies = append(step.Cookies, Cookie{
						ID: field.ID, Name: source.Name, Domain: source.CookieDomain, Required: field.Required,
					})
					break
				}
			}
		}
	case next.Type == bridgev2.LoginStepTypeUserInput && next.UserInputParams != nil:
		for _, field := range next.UserInputParams.Fields {
			out := Field{ID: field.ID, Name: field.Name.String(), Type: string(field.Type), Pattern: field.Pattern}
			for _, option := range field.Options {
				out.Options = append(out.Options, option.Value)
			}
			step.Fields = append(step.Fields, out)
		}
	case next.Type == bridgev2.LoginStepTypeDisplayAndWait && next.DisplayAndWaitParams != nil:
		// A QR code is not for a phone that is the one scanning it.
		if next.DisplayAndWaitParams.Type != bridgev2.LoginDisplayTypeCode {
			return Step{}, fmt.Errorf("unsupported display %q", next.DisplayAndWaitParams.Type)
		}
		step.Display, step.DisplayData = string(next.DisplayAndWaitParams.Type), next.DisplayAndWaitParams.Data
	case next.Type == bridgev2.LoginStepTypeComplete:
	default:
		return Step{}, fmt.Errorf("unsupported login step %q", next.Type)
	}
	return step, nil
}

// LoggedIn reports whether there is a login. It reads the database only, so it
// works while halted.
func (e *Engine) LoggedIn(ctx context.Context) (bool, error) {
	e.mu.Lock()
	br := e.br
	e.mu.Unlock()
	logins, err := br.DB.UserLogin.GetAllForUser(ctx, owner)
	if err != nil {
		return false, fmt.Errorf("read logins: %w", err)
	}
	return len(logins) > 0, nil
}

// AccountName returns the name the network gave the login if it is a phone
// number, "+" and digits, and "" otherwise.
func (e *Engine) AccountName(ctx context.Context) string {
	e.mu.Lock()
	br := e.br
	e.mu.Unlock()
	if br == nil {
		return ""
	}
	logins, err := br.DB.UserLogin.GetAllForUser(ctx, owner)
	if err != nil || len(logins) == 0 {
		return ""
	}
	name := logins[0].RemoteName
	digits := strings.TrimPrefix(name, "+")
	if digits == name || digits == "" || strings.Trim(digits, "0123456789") != "" {
		return ""
	}
	return name
}
