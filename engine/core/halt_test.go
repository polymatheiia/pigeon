package core

import (
	"errors"
	"fmt"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"
	"go.mau.fi/whatsmeow"
	"maunium.net/go/mautrix/bridgev2/status"

	"unifiedmessenger/engine/fakenet"
	"unifiedmessenger/engine/localmatrix"
)

func halted(e *Engine) bool {
	is, _ := e.Halted()
	return is
}

// requireStaysHalted reopens the engine and checks that it stayed stopped.
func requireStaysHalted(t *testing.T, e *Engine, net *fakenet.Network, dir, code string) *Engine {
	t.Helper()
	e.Close()
	connects := net.Connects()
	e = open(t, dir, net, nil)
	is, got := e.Halted()
	require.True(t, is)
	require.Equal(t, code, got)
	require.Equal(t, connects, net.Connects(), "a halted engine connected")
	return e
}

func requireRefusesEverything(t *testing.T, e *Engine, chatID string) {
	t.Helper()
	_, err := e.Send(ctx, chatID, "yo")
	require.ErrorIs(t, err, ErrHalted)
	require.ErrorIs(t, e.MarkRead(ctx, chatID), ErrHalted)
	_, err = e.LoadOlder(ctx, chatID)
	require.ErrorIs(t, err, ErrHalted)
}

func TestReopenConnectsWhenNotHalted(t *testing.T) {
	e, net, dir := loggedIn(t)
	e.Close()
	connects := net.Connects()
	open(t, dir, net, nil)
	require.Equal(t, connects+1, net.Connects())
}

func TestBadStateHalts(t *testing.T) {
	for _, state := range []status.BridgeStateEvent{status.StateBadCredentials, status.StateUnknownError} {
		t.Run(string(state), func(t *testing.T) {
			dir, net, s := t.TempDir(), fakenet.New(), &sink{}
			e := open(t, dir, net, s)
			require.NoError(t, net.AddLogin(ctx))
			net.Deliver("c1", "m1", "bob", "hi")
			chatID := onlyChat(t, e).ID
			net.SetState(status.BridgeState{StateEvent: state, Error: "fb-checkpoint"})
			require.Eventually(t, func() bool {
				return s.has(localmatrix.Event{Type: "state", Status: "halted", Detail: "fb-checkpoint"})
			}, 5*time.Second, 10*time.Millisecond)
			requireRefusesEverything(t, e, chatID)
			e = requireStaysHalted(t, e, net, dir, "fb-checkpoint")
			requireRefusesEverything(t, e, chatID)
			require.Empty(t, net.Sent())
		})
	}
}

func TestSendWarningHalts(t *testing.T) {
	for code, sendErr := range map[string]error{
		"checkpoint":   httpclient.ErrCheckpointRequired,
		"challenge":    httpclient.ErrChallengeRequired,
		"consent":      httpclient.ErrConsentRequired,
		"suspended":    httpclient.ErrAccountSuspended,
		"logged-out":   httpclient.ErrTokenInvalidated,
		"rate-limited": httpclient.ErrRateLimited,
		"wa-limited":   whatsmeow.ErrIQRateOverLimit,
	} {
		t.Run(code, func(t *testing.T) {
			e, net, dir := loggedIn(t)
			net.FailSendsWith(fmt.Errorf("meta says: %w", sendErr))
			m := sendTo(t, e, net, "yo")
			require.Equal(t, "failed", m.Status)
			want := code
			if code == "wa-limited" {
				want = "rate-limited"
			}
			is, got := e.Halted()
			require.True(t, is)
			require.Equal(t, want, got)
			requireStaysHalted(t, e, net, dir, want)
		})
	}
}

func TestHistoryWarningHalts(t *testing.T) {
	e, net, chats := withChats(t, "c1")
	net.FailFetches(httpclient.ErrCheckpointRequired)
	_, err := e.LoadOlder(ctx, chats["c1"])
	require.ErrorIs(t, err, httpclient.ErrCheckpointRequired)
	is, code := e.Halted()
	require.True(t, is)
	require.Equal(t, "checkpoint", code)
	_, err = e.LoadOlder(ctx, chats["c1"])
	require.ErrorIs(t, err, ErrHalted)
	require.Equal(t, 1, net.FetchCount("c1"))
}

func TestQueuedHistoryRequestDoesNotRunAfterHalt(t *testing.T) {
	e, net, chats := withChats(t, "c1", "c2")
	net.FailFetches(httpclient.ErrRateLimited)
	errs := make(chan error, 2)
	for _, chatID := range chats {
		go func() {
			_, err := e.LoadOlder(ctx, chatID)
			errs <- err
		}()
	}
	require.Error(t, <-errs)
	require.Error(t, <-errs)
	require.Equal(t, 1, net.FetchCount("c1")+net.FetchCount("c2"))
}

func TestStoredChatsStayReadableWhenHalted(t *testing.T) {
	e, net, dir := loggedIn(t)
	net.FailSendsWith(httpclient.ErrCheckpointRequired)
	chatID := sendTo(t, e, net, "yo").ChatID
	e = requireStaysHalted(t, e, net, dir, "checkpoint")
	require.Equal(t, chatID, onlyChat(t, e).ID)
	require.Len(t, messages(t, e, chatID), 2)
}

func TestOrdinaryTroubleDoesNotHalt(t *testing.T) {
	dir, net, s := t.TempDir(), fakenet.New(), &sink{}
	e := open(t, dir, net, s)
	require.NoError(t, net.AddLogin(ctx))
	net.FailSendsWith(errors.New("fake send failure"))
	sendTo(t, e, net, "yo")
	net.SetState(status.BridgeState{StateEvent: status.StateTransientDisconnect, Error: "fake-gone"})
	require.Eventually(t, func() bool {
		return s.has(localmatrix.Event{Type: "state", Status: "TRANSIENT_DISCONNECT", Detail: "fake-gone"})
	}, 5*time.Second, 10*time.Millisecond)
	require.False(t, halted(e))
}

func TestResumeNeedsConfirmation(t *testing.T) {
	e, net, dir := loggedIn(t)
	net.FailSendsWith(httpclient.ErrCheckpointRequired)
	chatID := sendTo(t, e, net, "yo").ChatID
	require.Error(t, e.Resume("yes"))
	require.True(t, halted(e))

	net.FailSendsWith(nil)
	connects := net.Connects()
	require.NoError(t, e.Resume("I checked the account"))
	require.False(t, halted(e))
	require.Equal(t, connects+1, net.Connects())
	_, err := e.Send(ctx, chatID, "again")
	require.NoError(t, err)
	require.Equal(t, []string{"again"}, net.Sent())
	e.Close()
	require.False(t, halted(open(t, dir, net, nil)))
}

// A state can arrive while the bridge is still starting.
func TestHaltDuringStartStaysStopped(t *testing.T) {
	e, net, dir := loggedIn(t)
	e.Close()
	net.SetStateOnConnect(status.BridgeState{StateEvent: status.StateBadCredentials, Error: "fb-checkpoint"})
	e = open(t, dir, net, nil)
	require.Eventually(t, func() bool { return halted(e) }, 5*time.Second, 10*time.Millisecond)
	requireStaysHalted(t, e, net, dir, "fb-checkpoint")
}

// mautrix-meta retries or only logs some account errors, such as a rate limit
// while connecting. The log line is then the only sign.
func TestLoggedWarningHalts(t *testing.T) {
	e, net, dir := loggedIn(t)
	e.br.Log.Error().Err(errors.New("some other failure")).Msg("checkpoint required")
	require.False(t, halted(e), "only the error field counts")
	e.br.Log.Error().Err(fmt.Errorf("load page: %w", httpclient.ErrRateLimited)).Msg("Failed to load messages page")
	require.True(t, halted(e))
	requireStaysHalted(t, e, net, dir, "rate-limited")
}
