package core

import (
	"context"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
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
}

func (n *qrNetwork) CreateLogin(_ context.Context, user *bridgev2.User, _ string) (bridgev2.LoginProcess, error) {
	return &qrProcess{n: n, user: user}, nil
}

type qrProcess struct {
	n    *qrNetwork
	user *bridgev2.User
}

func (p *qrProcess) Start(context.Context) (*bridgev2.LoginStep, error) {
	p.n.starts++
	return &bridgev2.LoginStep{
		Type: bridgev2.LoginStepTypeDisplayAndWait, StepID: "qr", Instructions: l10n.Unlocalized("Scan"),
		DisplayAndWaitParams: &bridgev2.LoginDisplayAndWaitParams{Type: bridgev2.LoginDisplayTypeQR, Data: "sgnl://fake"},
	}, nil
}

func (p *qrProcess) Cancel() {}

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
		Profile: &Profile{Source: "signal", SharedProcess: true, QRLogin: true},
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
