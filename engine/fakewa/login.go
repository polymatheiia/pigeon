package fakewa

import (
	"context"
	"fmt"
	"regexp"
	"slices"
	"strings"

	"go.mau.fi/mautrix-whatsapp/pkg/connector"
	"go.mau.fi/util/l10n"
	"maunium.net/go/mautrix/bridgev2"
)

// pairing is what the network records and scripts about linking by phone number.
type pairing struct {
	codes    []string
	phones   []string
	requests int
	err      error
	held     chan struct{}
	// entered and expired end the wait for the code. A new login makes new ones.
	entered, expired chan struct{}
	cancels          int
}

func (n *Network) resetPairing() {
	n.pairing.entered, n.pairing.expired = make(chan struct{}), make(chan struct{})
}

// PairingCodes returns the codes the network made.
func (n *Network) PairingCodes() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.pairing.codes)
}

// PairingPhones returns the phone numbers as the network got them.
func (n *Network) PairingPhones() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.pairing.phones)
}

// PairingRequests returns how many times a code was asked for, including the
// asks that failed.
func (n *Network) PairingRequests() int {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.pairing.requests
}

// LoginCancels returns how many login processes were cancelled.
func (n *Network) LoginCancels() int {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.pairing.cancels
}

// EnterCode is the owner entering the code on the phone: the wait ends with the
// account linked.
func (n *Network) EnterCode() {
	n.mu.Lock()
	defer n.mu.Unlock()
	closeOnce(n.pairing.entered)
}

// ExpireCode lets the code run out: the wait ends with a timeout.
func (n *Network) ExpireCode() {
	n.mu.Lock()
	defer n.mu.Unlock()
	closeOnce(n.pairing.expired)
}

func closeOnce(c chan struct{}) {
	select {
	case <-c:
	default:
		close(c)
	}
}

// FailPairing makes asking for a code fail with a given error. Nil ends it.
func (n *Network) FailPairing(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.pairing.err = err
}

// HoldPairing keeps the next requests for a code open until release is called.
func (n *Network) HoldPairing() (release func()) {
	n.mu.Lock()
	defer n.mu.Unlock()
	held := make(chan struct{})
	n.pairing.held = held
	return func() { closeOnce(held) }
}

// GetLoginFlows offers the phone number flow only, which is the one the engine
// uses.
func (n *Network) GetLoginFlows() []bridgev2.LoginFlow {
	return []bridgev2.LoginFlow{{
		Name:        l10n.Unlocalized("Phone number"),
		Description: l10n.Unlocalized("Link with a code"),
		ID:          connector.LoginFlowIDPhone,
	}}
}

func (n *Network) CreateLogin(_ context.Context, user *bridgev2.User, flowID string) (bridgev2.LoginProcess, error) {
	if flowID != connector.LoginFlowIDPhone {
		return nil, bridgev2.ErrInvalidLoginFlowID
	}
	n.mu.Lock()
	defer n.mu.Unlock()
	n.resetPairing()
	return &loginProcess{n: n, user: user, entered: n.pairing.entered, expired: n.pairing.expired}, nil
}

type loginProcess struct {
	n       *Network
	user    *bridgev2.User
	entered chan struct{}
	expired chan struct{}
}

var _ bridgev2.LoginProcessUserInput = (*loginProcess)(nil)
var _ bridgev2.LoginProcessDisplayAndWait = (*loginProcess)(nil)

// Start asks for the phone number, as the real connector does.
func (p *loginProcess) Start(context.Context) (*bridgev2.LoginStep, error) {
	return &bridgev2.LoginStep{
		Type:   bridgev2.LoginStepTypeUserInput,
		StepID: connector.LoginStepIDPhoneNumber,
		UserInputParams: &bridgev2.LoginUserInputParams{
			Fields: []bridgev2.LoginInputDataField{{
				Type:           bridgev2.LoginInputFieldTypePhoneNumber,
				ID:             "phone_number",
				Name:           l10n.Unlocalized("Phone number"),
				AutofillDomain: "whatsapp.com",
			}},
		},
	}, nil
}

func (p *loginProcess) Cancel() {
	p.n.mu.Lock()
	defer p.n.mu.Unlock()
	p.n.pairing.cancels++
}

var notDigits = regexp.MustCompile(`[^0-9]`)

// SubmitUserInput takes the phone number and answers with the code to enter on
// the phone.
func (p *loginProcess) SubmitUserInput(ctx context.Context, input map[string]string) (*bridgev2.LoginStep, error) {
	p.n.mu.Lock()
	p.n.pairing.requests++
	held, failure := p.n.pairing.held, p.n.pairing.err
	p.n.mu.Unlock()
	if held != nil {
		select {
		case <-held:
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	if failure != nil {
		return nil, failure
	}
	// The same checks whatsmeow makes of the number.
	digits := notDigits.ReplaceAllString(input["phone_number"], "")
	if len(digits) <= 6 {
		return nil, connector.ErrPhoneNumberTooShort
	} else if strings.HasPrefix(digits, "0") {
		return nil, connector.ErrPhoneNumberIsNotInternational
	}
	p.n.mu.Lock()
	defer p.n.mu.Unlock()
	p.n.pairing.phones = append(p.n.pairing.phones, input["phone_number"])
	code := fmt.Sprintf("ABCD-%04d", len(p.n.pairing.codes)+1)
	p.n.pairing.codes = append(p.n.pairing.codes, code)
	return &bridgev2.LoginStep{
		Type:         bridgev2.LoginStepTypeDisplayAndWait,
		StepID:       connector.LoginStepIDCode,
		Instructions: l10n.Unlocalized("Enter the code on your phone"),
		DisplayAndWaitParams: &bridgev2.LoginDisplayAndWaitParams{
			Type: bridgev2.LoginDisplayTypeCode,
			Data: code,
		},
	}, nil
}

// Wait blocks until EnterCode or ExpireCode. As upstream does, the login is
// created and connected before the complete step.
func (p *loginProcess) Wait(ctx context.Context) (*bridgev2.LoginStep, error) {
	select {
	case <-ctx.Done():
		p.Cancel()
		return nil, ctx.Err()
	case <-p.expired:
		return nil, connector.ErrLoginTimeout
	case <-p.entered:
	}
	login, err := p.user.NewLogin(ctx, newLogin(), &bridgev2.NewLoginParams{DeleteOnConflict: true})
	if err != nil {
		return nil, fmt.Errorf("failed to create user login: %w", err)
	}
	login.Client.Connect(login.Log.WithContext(login.Bridge.BackgroundCtx))
	return &bridgev2.LoginStep{
		Type:         bridgev2.LoginStepTypeComplete,
		StepID:       connector.LoginStepIDComplete,
		Instructions: l10n.Unlocalized("Linked " + login.RemoteName),
		CompleteParams: &bridgev2.LoginCompleteParams{
			UserLoginID: login.ID,
			UserLogin:   login,
		},
	}, nil
}
