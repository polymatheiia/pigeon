package core

import (
	"context"
	"errors"
	"fmt"
	"sync/atomic"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"
	"go.mau.fi/mautrix-whatsapp/pkg/waid"
	"go.mau.fi/util/l10n"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/bridgev2/status"

	"pigeon/engine/fakewa"
)

// qrNetwork is a fake network that links by a QR code. links holds what each
// wait ends with: "" a fresh code, else the account that scanned.
type qrNetwork struct {
	*fakewa.Network
	links  chan string
	starts int
	// startErr is what the next start fails with.
	startErr error
	// hangs makes a start wait until it is given up, and says that it waits.
	hangs     chan struct{}
	cancelled atomic.Int32
}

func (n *qrNetwork) CreateLogin(_ context.Context, user *bridgev2.User, _ string) (bridgev2.LoginProcess, error) {
	return &qrProcess{n: n, user: user}, nil
}

type qrProcess struct {
	n    *qrNetwork
	user *bridgev2.User
}

func (p *qrProcess) Start(ctx context.Context) (*bridgev2.LoginStep, error) {
	p.n.starts++
	if p.n.hangs != nil {
		p.n.hangs <- struct{}{}
		<-ctx.Done()
		return nil, bridgev2.ErrLoginCancelled
	}
	if err := p.n.startErr; err != nil {
		p.n.startErr = nil
		return nil, err
	}
	return &bridgev2.LoginStep{
		Type: bridgev2.LoginStepTypeDisplayAndWait, StepID: "qr", Instructions: l10n.Unlocalized("Scan"),
		DisplayAndWaitParams: &bridgev2.LoginDisplayAndWaitParams{Type: bridgev2.LoginDisplayTypeQR, Data: "sgnl://fake"},
	}, nil
}

func (p *qrProcess) Cancel() { p.n.cancelled.Add(1) }

func (p *qrProcess) Wait(ctx context.Context) (*bridgev2.LoginStep, error) {
	var account string
	select {
	case account = <-p.n.links:
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	if account == "" {
		return p.Start(ctx)
	}
	login, err := p.user.NewLogin(ctx, &database.UserLogin{
		ID: networkid.UserLoginID(account), RemoteName: account, Metadata: &waid.UserLoginMetadata{},
	}, &bridgev2.NewLoginParams{DeleteOnConflict: true})
	if err != nil {
		return nil, err
	}
	return &bridgev2.LoginStep{
		Type: bridgev2.LoginStepTypeComplete, StepID: "done",
		CompleteParams: &bridgev2.LoginCompleteParams{UserLoginID: login.ID, UserLogin: login},
	}, nil
}

func openQR(t *testing.T, now func() time.Time) (*Engine, *qrNetwork) {
	t.Helper()
	net := &qrNetwork{Network: fakewa.New(), links: make(chan string, 4)}
	e, err := Open(ctx, Config{
		DataDir: t.TempDir(), Key: make([]byte, 32), Network: net, Now: now, ConnectWindow: time.Millisecond,
		Profile: &Profile{Source: "signal", SharedProcess: true, QRLogin: true,
			LogInAgain: map[string]string{"signal-logged-out": NeedsLogin}},
	})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	return e, net
}

func TestQRLoginShowsEachNewCodeUntilScanned(t *testing.T) {
	e, net := openQR(t, time.Now)
	step, err := e.StartLogin(ctx, "qr")
	require.NoError(t, err)
	assert.Equal(t, "display_and_wait", step.Type)
	assert.Equal(t, "qr", step.Display)
	assert.Equal(t, "sgnl://fake", step.DisplayData)

	net.links <- ""
	step, err = e.WaitLogin(ctx)
	require.NoError(t, err)
	assert.Equal(t, "qr", step.Display)

	net.links <- "account-a"
	step, err = e.WaitLogin(ctx)
	require.NoError(t, err)
	assert.Equal(t, "complete", step.Type)
	loggedIn, err := e.LoggedIn(ctx)
	require.NoError(t, err)
	assert.True(t, loggedIn)
}

// Each code asked for is a request to the network, as a pairing code is.
func TestQRLoginStartsAreLimited(t *testing.T) {
	now := time.Now()
	e, net := openQR(t, func() time.Time { return now })
	for range pairingLimit {
		_, err := e.StartLogin(ctx, "qr")
		require.NoError(t, err)
		now = now.Add(pairingGap)
	}
	_, err := e.StartLogin(ctx, "qr")
	assert.ErrorIs(t, err, ErrPairingLimit)
	assert.Equal(t, pairingLimit, net.starts)
}

// A QR code cannot be checked before it is scanned: another account is taken off
// again.
func TestQRLoginAgainRefusesAnotherAccount(t *testing.T) {
	now := time.Now()
	e, net := openQR(t, func() time.Time { return now })
	_, err := e.StartLogin(ctx, "qr")
	require.NoError(t, err)
	net.links <- "account-a"
	_, err = e.WaitLogin(ctx)
	require.NoError(t, err)
	e.halt(string(status.BridgeStateErrorCode("signal-logged-out")))

	now = now.Add(pairingGap)
	_, err = e.LogInAgain(ctx, resumeConfirmation, "qr")
	require.NoError(t, err)
	net.links <- "account-b"
	_, err = e.WaitLogin(ctx)
	require.ErrorIs(t, err, ErrOtherAccount)
	br := e.br
	logins, err := br.DB.UserLogin.GetAllForUser(ctx, owner)
	require.NoError(t, err)
	require.Len(t, logins, 1)
	assert.EqualValues(t, "account-a", logins[0].ID)
	halted, _ := e.Halted()
	assert.True(t, halted)

	now = now.Add(pairingGap)
	_, err = e.LogInAgain(ctx, resumeConfirmation, "qr")
	require.NoError(t, err)
	net.links <- "account-a"
	_, err = e.WaitLogin(ctx)
	require.NoError(t, err)
	halted, _ = e.Halted()
	assert.False(t, halted)
}

// A start that fails, offline or with a code of the network's, says nothing
// about the account: nothing is recorded, and a halt that the login was to end
// stays as it was.
func TestQRLoginThatCannotStartDoesNotHalt(t *testing.T) {
	now := time.Now()
	e, net := openQR(t, func() time.Time { return now })
	for _, failure := range []error{
		errors.New("failed to open websocket: dial tcp: no route to host"), bridgev2.ErrLoginTimedOut,
	} {
		net.startErr = failure
		_, err := e.StartLogin(ctx, "qr")
		require.ErrorIs(t, err, failure)
		halted, code := e.Halted()
		assert.False(t, halted, code)
		now = now.Add(pairingGap)
	}

	e.halt("signal-logged-out")
	net.startErr = errors.New("offline")
	_, err := e.LogInAgain(ctx, resumeConfirmation, "qr")
	require.Error(t, err)
	code, err := readHalt(e.cfg.DataDir)
	require.NoError(t, err)
	assert.Equal(t, "signal-logged-out", code)
}

// An account warning at the start halts as anywhere else.
func TestQRLoginStartHaltsOnAnAccountError(t *testing.T) {
	e, net := openQR(t, time.Now)
	net.startErr = httpclient.ErrRateLimited
	_, err := e.StartLogin(ctx, "qr")
	require.ErrorIs(t, err, ErrHalted)
	halted, code := e.Halted()
	assert.True(t, halted)
	assert.Equal(t, "rate-limited", code)
}

// expectingNetwork refuses the scan of an account other than the one it expects,
// as Signal's does, before anything connects.
type expectingNetwork struct {
	*qrNetwork
	expected  networkid.UserLoginID
	connected []networkid.UserLoginID
}

func (n *expectingNetwork) ExpectAccount(id networkid.UserLoginID) { n.expected = id }

func (n *expectingNetwork) LoadUserLogin(ctx context.Context, login *bridgev2.UserLogin) error {
	if n.expected != "" && login.ID != n.expected {
		return fmt.Errorf("load: %w", ErrOtherAccount)
	}
	n.connected = append(n.connected, login.ID)
	return n.qrNetwork.LoadUserLogin(ctx, login)
}

func TestQRLoginAgainTellsTheNetworkWhichAccountToExpect(t *testing.T) {
	now := time.Now()
	e, net := openQR(t, func() time.Time { return now })
	expecting := &expectingNetwork{qrNetwork: net}
	e.cfg.Network = expecting
	_, err := e.StartLogin(ctx, "qr")
	require.NoError(t, err)
	assert.Empty(t, expecting.expected)
	net.links <- "account-a"
	_, err = e.WaitLogin(ctx)
	require.NoError(t, err)
	e.halt("signal-logged-out")

	now = now.Add(pairingGap)
	_, err = e.LogInAgain(ctx, resumeConfirmation, "qr")
	require.NoError(t, err)
	assert.EqualValues(t, "account-a", expecting.expected)
	net.links <- "account-b"
	_, err = e.WaitLogin(ctx)
	assert.Equal(t, ErrOtherAccount, err)
	assert.NotContains(t, expecting.connected, networkid.UserLoginID("account-b"))
	logins, err := e.br.DB.UserLogin.GetAllForUser(ctx, owner)
	require.NoError(t, err)
	require.Len(t, logins, 1)
	assert.EqualValues(t, "account-a", logins[0].ID)
}

// A wait holds the login for as long as a code is shown: CancelLogin ends it at
// once, and nothing is left of the login.
func TestCancelLoginEndsTheWaitForTheScan(t *testing.T) {
	now := time.Now()
	e, net := openQR(t, func() time.Time { return now })
	_, err := e.StartLogin(ctx, "qr")
	require.NoError(t, err)
	waited := make(chan error, 1)
	go func() {
		_, err := e.WaitLogin(ctx)
		waited <- err
	}()
	// Either side of the wait beginning.
	time.Sleep(20 * time.Millisecond)
	start := time.Now()
	e.CancelLogin()
	assert.Less(t, time.Since(start), 5*time.Second)
	select {
	case err = <-waited:
		// Had the wait not begun, there was no code to wait for any more.
		assert.Error(t, err)
	case <-time.After(5 * time.Second):
		t.Fatal("the wait goes on")
	}
	assert.Positive(t, net.cancelled.Load())
	_, err = e.WaitLogin(ctx)
	assert.Error(t, err)
	halted, code := e.Halted()
	assert.False(t, halted, code)
	// Nothing to cancel is no error.
	e.CancelLogin()
}

func TestCancelLoginEndsAStartThatWaitsForItsCode(t *testing.T) {
	e, net := openQR(t, time.Now)
	net.hangs = make(chan struct{})
	started := make(chan error, 1)
	go func() {
		_, err := e.StartLogin(ctx, "qr")
		started <- err
	}()
	<-net.hangs
	e.CancelLogin()
	select {
	case err := <-started:
		assert.Equal(t, ErrLoginCancelled, err)
	case <-time.After(5 * time.Second):
		t.Fatal("the start goes on")
	}
	halted, code := e.Halted()
	assert.False(t, halted, code)
}
