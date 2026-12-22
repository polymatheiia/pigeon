package whatsapp_test

import (
	"fmt"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/whatsmeow"
	"maunium.net/go/mautrix/bridgev2/status"

	"pigeon/engine/core"
	"pigeon/engine/fakewa"
	"pigeon/engine/localmatrix"
	"pigeon/engine/whatsapp"
)

// events records what an engine reports.
type events struct {
	mu   sync.Mutex
	list []localmatrix.Event
}

func (s *events) add(e localmatrix.Event) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.list = append(s.list, e)
}

func (s *events) saw(match func(localmatrix.Event) bool) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, e := range s.list {
		if match(e) {
			return true
		}
	}
	return false
}

// account is one WhatsApp engine on a fake network.
type account struct {
	e      *core.Engine
	net    *fakewa.Network
	dir    string
	events *events
}

func openAccount(t *testing.T, source, dir string, net *fakewa.Network) *account {
	t.Helper()
	a := &account{net: net, dir: dir, events: &events{}}
	e, err := core.Open(ctx, core.Config{
		DataDir: dir, Key: make([]byte, 32), Network: net, Sink: a.events.add,
		Profile: whatsapp.Profile(source), ConnectWindow: time.Millisecond,
	})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	a.e = e
	return a
}

func newAccount(t *testing.T, source string) *account {
	t.Helper()
	a := openAccount(t, source, t.TempDir(), fakewa.New())
	require.NoError(t, a.net.AddLogin(ctx))
	return a
}

// state is a connection state the way the connector reports it.
func state(event status.BridgeStateEvent, code string) status.BridgeState {
	return status.BridgeState{StateEvent: event, Error: status.BridgeStateErrorCode(code)}
}

func (a *account) waitHalted(t *testing.T, code string) {
	t.Helper()
	require.Eventually(t, func() bool {
		is, got := a.e.Halted()
		return is && got == code
	}, 5*time.Second, 10*time.Millisecond)
}

// settle returns once the engine has handled every state sent before it.
func (a *account) settle(t *testing.T) {
	t.Helper()
	sentinel := fmt.Sprintf("wa-sentinel-%d", time.Now().UnixNano())
	a.net.SetState(state(status.StateConnected, sentinel))
	require.Eventually(t, func() bool {
		return a.events.saw(func(e localmatrix.Event) bool { return e.Type == "state" && e.Detail == sentinel })
	}, 5*time.Second, 10*time.Millisecond)
}

func (a *account) recorded() bool {
	_, err := os.Stat(filepath.Join(a.dir, "halted"))
	return err == nil
}

func (a *account) chat(t *testing.T) string {
	t.Helper()
	a.net.Deliver("c1", "m1", "bob", "hi")
	chats, err := a.e.Chats(ctx)
	require.NoError(t, err)
	require.Len(t, chats, 1)
	return chats[0].ID
}

func TestBanHaltsOnlyThatAccount(t *testing.T) {
	one, two := newAccount(t, "whatsapp1"), newAccount(t, "whatsapp2")
	chat1, chat2 := one.chat(t), two.chat(t)

	one.net.SetState(state(status.StateBadCredentials, "wa-temporary-ban"))
	one.waitHalted(t, "wa-temporary-ban")
	assert.True(t, one.recorded())
	assert.False(t, two.recorded())
	is, _ := two.e.Halted()
	assert.False(t, is)

	_, err := one.e.Send(ctx, chat1, "no")
	require.ErrorIs(t, err, core.ErrHalted)
	_, err = two.e.Send(ctx, chat2, "yes")
	require.NoError(t, err)
	require.Eventually(t, func() bool { return len(two.net.Sent()) == 1 }, 5*time.Second, 10*time.Millisecond)
	assert.Empty(t, one.net.Sent())
	assert.Zero(t, one.net.Attempts())
}

func TestHaltedStatesNameTheirAccount(t *testing.T) {
	one := newAccount(t, "whatsapp1")
	one.net.SetState(state(status.StateBadCredentials, "wa-logged-out"))
	one.waitHalted(t, "wa-logged-out")
	// The engine is halted a moment before it says so.
	require.Eventually(t, func() bool {
		return one.events.saw(func(e localmatrix.Event) bool {
			return e.Type == "state" && e.Status == "halted" && e.Network == "whatsapp1"
		})
	}, 5*time.Second, 10*time.Millisecond)
}

func TestAccountWarningsHalt(t *testing.T) {
	for _, tc := range []struct {
		event status.BridgeStateEvent
		code  string
	}{
		{status.StateBadCredentials, "wa-logged-out"},
		{status.StateBadCredentials, "wa-main-device-gone"},
		{status.StateBadCredentials, "wa-unknown-logout"},
		{status.StateBadCredentials, "wa-not-logged-in"},
		{status.StateBadCredentials, "wa-temporary-ban"},
		{status.StateUnknownError, "wa-client-outdated"},
		{status.StateUnknownError, "wa-stream-replaced"},
		{status.StateUnknownError, "wa-connect-failure-403"},
		{status.StateUnknownError, "wa-connect-failure-401"},
		{status.StateUnknownError, "wa-connect-failure-405"},
		// Whatever else says that the account is broken.
		{status.StateBadCredentials, "wa-something-new"},
	} {
		t.Run(tc.code, func(t *testing.T) {
			a := newAccount(t, "whatsapp1")
			a.net.SetState(state(tc.event, tc.code))
			a.waitHalted(t, tc.code)
			assert.True(t, a.recorded())
			assert.False(t, a.e.Reconnectable())
		})
	}
}

func TestHaltSurvivesRestart(t *testing.T) {
	dir, net := t.TempDir(), fakewa.New()
	a := openAccount(t, "whatsapp1", dir, net)
	require.NoError(t, net.AddLogin(ctx))
	chat := a.chat(t)
	net.SetState(state(status.StateBadCredentials, "wa-temporary-ban"))
	a.waitHalted(t, "wa-temporary-ban")
	a.e.Close()
	connects := net.Connects()

	again := openAccount(t, "whatsapp1", dir, net)
	is, code := again.e.Halted()
	assert.True(t, is)
	assert.Equal(t, "wa-temporary-ban", code)
	assert.Equal(t, connects, net.Connects(), "a halted account connected")
	_, err := again.e.Send(ctx, chat, "no")
	require.ErrorIs(t, err, core.ErrHalted)
	assert.Empty(t, net.Sent())
}

func TestTransientStatesDoNotHalt(t *testing.T) {
	a := newAccount(t, "whatsapp1")
	for _, tc := range []struct {
		event status.BridgeStateEvent
		code  string
	}{
		{status.StateTransientDisconnect, "wa-transient-disconnect"},
		{status.StateTransientDisconnect, "wa-keepalive-timeout"},
		{status.StateTransientDisconnect, "wa-phone-offline"},
		{status.StateConnecting, "wa-connecting"},
		{status.StateTransientDisconnect, "wa-not-connected"},
		// Even on a state that otherwise says the account is broken.
		{status.StateUnknownError, "wa-keepalive-timeout"},
		{status.StateUnknownError, "wa-not-connected"},
		{status.StateConnected, ""},
	} {
		a.net.SetState(state(tc.event, tc.code))
		a.settle(t)
		is, code := a.e.Halted()
		require.False(t, is, "%s halted with %q", tc.code, code)
	}
	assert.False(t, a.recorded())
}

func TestConnectFailure503StopsUntilRestart(t *testing.T) {
	for _, code := range []string{"wa-connect-failure-503", "wa-connect-failure-500", "wa-connection-failed", "wa-stream-error"} {
		t.Run(code, func(t *testing.T) {
			a := newAccount(t, "whatsapp1")
			a.chat(t)
			connects := a.net.Connects()
			a.net.SetState(state(status.StateUnknownError, code))
			a.waitHalted(t, code)
			assert.True(t, a.e.Reconnectable())
			assert.False(t, a.recorded())

			require.NoError(t, a.e.Reconnect())
			<-a.e.Started()
			is, _ := a.e.Halted()
			assert.False(t, is)
			assert.Equal(t, connects+1, a.net.Connects())
		})
	}
}

func TestConnectFailure403Halts(t *testing.T) {
	a := newAccount(t, "whatsapp1")
	a.net.SetState(state(status.StateUnknownError, "wa-connect-failure-403"))
	a.waitHalted(t, "wa-connect-failure-403")
	assert.False(t, a.e.Reconnectable())
	assert.ErrorIs(t, a.e.Reconnect(), core.ErrHalted)
}

func TestRateLimitedSendHalts(t *testing.T) {
	a := newAccount(t, "whatsapp1")
	chat := a.chat(t)
	a.net.FailSendsWith(fmt.Errorf("sending: %w", whatsmeow.ErrIQRateOverLimit))
	_, err := a.e.Send(ctx, chat, "yo")
	require.NoError(t, err)
	a.waitHalted(t, "rate-limited")
	assert.True(t, a.recorded())
}

func TestForbiddenSendHalts(t *testing.T) {
	for _, sendErr := range []error{whatsmeow.ErrIQForbidden, whatsmeow.ErrIQNotAuthorized} {
		a := newAccount(t, "whatsapp1")
		chat := a.chat(t)
		a.net.FailSendsWith(fmt.Errorf("sending: %w", sendErr))
		_, err := a.e.Send(ctx, chat, "yo")
		require.NoError(t, err)
		a.waitHalted(t, "forbidden")
	}
}

// whatsmeow logs these errors for harmless things too (the info of a group one
// was removed from, a contact's hidden picture), so the log never halts for
// them. What a send returns does.
func TestForbiddenInTheLogDoesNotHalt(t *testing.T) {
	for _, forbidden := range []error{whatsmeow.ErrIQForbidden, whatsmeow.ErrIQNotAuthorized} {
		a := newAccount(t, "whatsapp1")
		chat := a.chat(t)
		a.net.LogError(fmt.Errorf("get group info: %w", forbidden), "Failed to get group info")
		a.settle(t)
		is, code := a.e.Halted()
		require.False(t, is, "a logged %v halted with %q", forbidden, code)
		assert.False(t, a.recorded())

		// The same error returned by a send is the account's.
		a.net.FailSendsWith(fmt.Errorf("sending: %w", forbidden))
		_, err := a.e.Send(ctx, chat, "yo")
		require.NoError(t, err)
		a.waitHalted(t, "forbidden")
	}
}

// The errors that do halt from the log still do.
func TestRateLimitInTheLogHalts(t *testing.T) {
	a := newAccount(t, "whatsapp1")
	a.net.LogError(fmt.Errorf("sync: %w", whatsmeow.ErrIQRateOverLimit), "Failed to sync")
	a.waitHalted(t, "rate-limited")
}

func TestRefusedSendHalts(t *testing.T) {
	a := newAccount(t, "whatsapp1")
	chat := a.chat(t)
	a.net.FailSendsWith(fmt.Errorf("%w %d", whatsmeow.ErrServerReturnedError, 463))
	_, err := a.e.Send(ctx, chat, "yo")
	require.NoError(t, err)
	a.waitHalted(t, "send-rejected")
	assert.True(t, a.recorded())
}

// An error that says nothing about the account leaves it running.
func TestOtherSendErrorsDoNotHalt(t *testing.T) {
	a := newAccount(t, "whatsapp1")
	chat := a.chat(t)
	a.net.FailSendsWith(fmt.Errorf("sending: %w", whatsmeow.ErrIQNotFound))
	_, err := a.e.Send(ctx, chat, "yo")
	require.NoError(t, err)
	require.Eventually(t, func() bool { return a.net.Attempts() == 1 }, 5*time.Second, 10*time.Millisecond)
	a.settle(t)
	is, _ := a.e.Halted()
	assert.False(t, is)
}
