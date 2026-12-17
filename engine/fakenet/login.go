package fakenet

import (
	"context"
	"errors"
	"fmt"
	"net/http"
	"sync"

	"go.mau.fi/mautrix-meta/pkg/messagix/loginerrors"
	"go.mau.fi/mautrix-meta/pkg/messagix/securehistory"
	"go.mau.fi/mautrix-meta/pkg/metaid"
	"go.mau.fi/util/l10n"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
)

const (
	// PIN is the secure storage PIN the fake account accepts.
	PIN = "739184"
	// UserAgent is the agent the cookie step asks for.
	UserAgent = "FakeDesktop/1.0"
)

type loginScript struct {
	cookieErr   error
	pinLog      error
	pinHeld     chan struct{}
	pinTries    int
	attempts    int // PIN attempts left; zero means 3
	cookieCalls int
	cookieHeld  chan struct{}
	userAgent   string
	cookies     map[string]string
}

// FailCookies makes the cookie step fail with a given error.
func (n *Network) FailCookies(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.login.cookieErr = err
}

// SetPINAttempts sets how many wrong PINs the account takes.
func (n *Network) SetPINAttempts(left int) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.login.attempts = left
}

// LogOnPIN makes the PIN step only log an error and ask for the PIN again, as
// upstream does for failures it does not return.
func (n *Network) LogOnPIN(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.login.pinLog = err
}

// HoldCookies keeps the cookie step open until release is called.
func (n *Network) HoldCookies() (release func()) {
	n.mu.Lock()
	defer n.mu.Unlock()
	held := make(chan struct{})
	n.login.cookieHeld = held
	return sync.OnceFunc(func() { close(held) })
}

// HoldPIN keeps the PIN step open until release is called.
func (n *Network) HoldPIN() (release func()) {
	n.mu.Lock()
	defer n.mu.Unlock()
	held := make(chan struct{})
	n.login.pinHeld = held
	return func() { close(held) }
}

// PINTries returns how many PINs reached the network.
func (n *Network) PINTries() int {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.login.pinTries
}

// CookieCalls returns how many times cookies reached the network.
func (n *Network) CookieCalls() int {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.login.cookieCalls
}

// LoginRequest returns the user agent and cookies of the last cookie step.
func (n *Network) LoginRequest() (string, map[string]string) {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.login.userAgent, n.login.cookies
}

func (n *Network) CreateLogin(_ context.Context, user *bridgev2.User, flowID string) (bridgev2.LoginProcess, error) {
	n.mu.Lock()
	flow := n.variant.Flow
	n.mu.Unlock()
	if flow == "" {
		flow = "messenger"
	}
	if flowID != flow {
		return nil, bridgev2.ErrInvalidLoginFlowID
	}
	return &loginProcess{n: n, user: user}, nil
}

type loginProcess struct {
	n     *Network
	user  *bridgev2.User
	login *bridgev2.UserLogin
}

var _ bridgev2.LoginProcessCookies = (*loginProcess)(nil)
var _ bridgev2.LoginProcessUserInput = (*loginProcess)(nil)

func (p *loginProcess) Start(context.Context) (*bridgev2.LoginStep, error) {
	p.n.mu.Lock()
	names, domain := p.n.variant.Cookies, p.n.variant.CookieDomain
	agent := UserAgent
	if p.n.variant.NoUserAgent {
		agent = ""
	}
	p.n.mu.Unlock()
	if len(names) == 0 {
		names = []string{"c_user", "xs"}
	}
	if domain == "" {
		domain = "fake.test"
	}
	field := func(name string) bridgev2.LoginCookieField {
		return bridgev2.LoginCookieField{
			ID:       name,
			Required: true,
			Sources: []bridgev2.LoginCookieFieldSource{{
				Type: bridgev2.LoginCookieTypeCookie, Name: name, CookieDomain: domain,
			}},
		}
	}
	fields := make([]bridgev2.LoginCookieField, len(names))
	for i, name := range names {
		fields[i] = field(name)
	}
	return &bridgev2.LoginStep{
		Type:         bridgev2.LoginStepTypeCookies,
		StepID:       "fi.mau.meta.cookies",
		Instructions: l10n.Unlocalized("Sign in"),
		CookiesParams: &bridgev2.LoginCookiesParams{
			URL:               "https://fake.test/",
			UserAgent:         agent,
			Fields:            fields,
			WaitForURLPattern: "^https://fake\\.test/t/",
		},
	}, nil
}

func (p *loginProcess) Cancel() {}

func (p *loginProcess) SubmitCookies(ctx context.Context, cookies map[string]string) (*bridgev2.LoginStep, error) {
	p.n.mu.Lock()
	p.n.login.cookieCalls++
	p.n.login.cookies = cookies
	if req, ok := ctx.Value("fi.mau.provision.request").(*http.Request); ok {
		p.n.login.userAgent = req.Header.Get("User-Agent")
	}
	err, held := p.n.login.cookieErr, p.n.login.cookieHeld
	p.n.mu.Unlock()
	if held != nil {
		<-held
	}
	if err != nil {
		return nil, err
	}
	// As upstream does, the login is saved before the history steps.
	p.login, err = p.user.NewLogin(ctx, &database.UserLogin{ID: loginID, RemoteName: "fake"}, nil)
	if err != nil {
		return nil, err
	}
	p.n.mu.Lock()
	noHistory := p.n.variant.NoHistoryStep
	p.n.mu.Unlock()
	if noHistory {
		return completeStep(), nil
	}
	return selectStep(), nil
}

func (p *loginProcess) SubmitUserInput(ctx context.Context, input map[string]string) (*bridgev2.LoginStep, error) {
	if p.login == nil {
		return nil, errors.New("sign in first")
	}
	if choice, ok := input["history"]; ok {
		if choice == "restore" {
			return pinStep("Enter your PIN"), nil
		}
		return completeStep(), nil
	}
	p.n.mu.Lock()
	p.n.login.pinTries++
	held, logged := p.n.login.pinHeld, p.n.login.pinLog
	if p.n.login.attempts == 0 {
		p.n.login.attempts = 3
	}
	if input["pin"] != PIN {
		p.n.login.attempts--
	}
	left := p.n.login.attempts
	p.n.mu.Unlock()
	if held != nil {
		<-held
	}
	if logged != nil {
		p.login.Bridge.Log.Warn().Err(logged).Msg("Failed to restore history")
		return pinStep("Couldn't restore history"), nil
	}
	if input["pin"] != PIN {
		if left == 0 {
			return nil, loginerrors.HistoryPINLimit
		}
		return pinStep(fmt.Sprintf("%d attempts left", left)), nil
	}
	p.login.Metadata.(*metaid.UserLoginMetadata).HistoryDevice = &securehistory.Device{}
	if err := p.login.Save(ctx); err != nil {
		return nil, err
	}
	return completeStep(), nil
}

func selectStep() *bridgev2.LoginStep {
	return &bridgev2.LoginStep{
		Type:         bridgev2.LoginStepTypeUserInput,
		StepID:       "fi.mau.meta.history_restore",
		Instructions: l10n.Unlocalized("Restore history?"),
		UserInputParams: &bridgev2.LoginUserInputParams{Fields: []bridgev2.LoginInputDataField{{
			Type:    bridgev2.LoginInputFieldTypeSelect,
			ID:      "history",
			Name:    l10n.Unlocalized("Encrypted chat history"),
			Options: bridgev2.UnlocalizedOptions("restore", "skip"),
		}}},
	}
}

func pinStep(instructions string) *bridgev2.LoginStep {
	return &bridgev2.LoginStep{
		Type:         bridgev2.LoginStepTypeUserInput,
		StepID:       "fi.mau.meta.history_pin",
		Instructions: l10n.Unlocalized(instructions),
		UserInputParams: &bridgev2.LoginUserInputParams{Fields: []bridgev2.LoginInputDataField{{
			Type:     bridgev2.LoginInputFieldTypePassword,
			ID:       "pin",
			Name:     l10n.Unlocalized("PIN"),
			Optional: true,
			Pattern:  "^[0-9]{6}$",
		}}},
	}
}

func completeStep() *bridgev2.LoginStep {
	return &bridgev2.LoginStep{
		Type:         bridgev2.LoginStepTypeComplete,
		StepID:       "fi.mau.meta.complete",
		Instructions: l10n.Unlocalized("Logged in"),
	}
}
