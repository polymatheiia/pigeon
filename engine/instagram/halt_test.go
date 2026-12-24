package instagram_test

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/igconnector"
	"go.mau.fi/mautrix-meta/pkg/instameow"
	"go.mau.fi/mautrix-meta/pkg/messagix/dgw"
	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"
	"go.mau.fi/mautrix-meta/pkg/messagix/types"
	"maunium.net/go/mautrix/bridgev2/status"

	"pigeon/engine/core"
	"pigeon/engine/fakenet"
	"pigeon/engine/instagram"
	"pigeon/engine/localmatrix"
)

func TestEventsAreTaggedInstagram(t *testing.T) {
	a := newAccount(t)
	a.chat(t)
	require.Eventually(t, func() bool {
		return a.events.saw(func(e localmatrix.Event) bool { return e.Type == "message" })
	}, 5*time.Second, 10*time.Millisecond)
	for _, e := range a.events.all() {
		assert.Equal(t, "instagram", e.Network, e.Type)
	}
}

// Each of these says the account is broken: the engine stops for good.
func TestAccountWarningsHaltAndAreRecorded(t *testing.T) {
	cases := []struct {
		event status.BridgeStateEvent
		code  status.BridgeStateErrorCode
	}{
		{status.StateBadCredentials, igconnector.IGChallengeRequired},
		{status.StateBadCredentials, igconnector.IGAccountSuspended},
		{status.StateBadCredentials, igconnector.FBCheckpointRequired},
		{status.StateBadCredentials, igconnector.IGConsentRequired},
		{status.StateBadCredentials, igconnector.IGAccountRestricted},
		{status.StateBadCredentials, igconnector.MetaCookieRemoved},
		{status.StateBadCredentials, igconnector.MetaRedirectedToLoginPage},
		{status.StateBadCredentials, igconnector.DGWConnectionUnauthorized},
		{status.StateBadCredentials, igconnector.DGWMainStreamRejected},
		{status.StateBadCredentials, "meta-lserror-1357053"},
		{status.StateUnknownError, igconnector.MetaGraphQLError},
	}
	for _, c := range cases {
		t.Run(string(c.code), func(t *testing.T) {
			a := newAccount(t)
			a.net.SetState(state(c.event, string(c.code)))
			a.waitHalted(t, string(c.code))
			assert.True(t, a.recorded())
			assert.False(t, a.e.Reconnectable())
		})
	}
}

// Being offline says nothing about the account.
func TestOfflineStopsUntilRestartWithoutRecord(t *testing.T) {
	a := newAccount(t)
	s := state(status.StateUnknownError, string(igconnector.MetaConnectError))
	s.Info = map[string]any{"go_error": httpclient.ErrRequestFailed.Error()}
	a.net.SetState(s)
	a.waitHalted(t, string(igconnector.MetaConnectError))
	assert.False(t, a.recorded())
	assert.True(t, a.e.Reconnectable())
}

func TestMainStreamClosedStopsUntilReconnect(t *testing.T) {
	a := newAccount(t)
	a.net.SetState(state(status.StateUnknownError, string(igconnector.DGWMainStreamClosed)))
	a.waitHalted(t, string(igconnector.DGWMainStreamClosed))
	assert.False(t, a.recorded())
	assert.True(t, a.e.Reconnectable())
	connects := a.net.Connects()
	require.NoError(t, a.e.Reconnect())
	require.Eventually(t, func() bool { return a.net.Connects() == connects+1 }, 5*time.Second, 10*time.Millisecond)
}

// The client's own retries are not a reason to stop.
func TestTransientStatesDoNotHalt(t *testing.T) {
	a := newAccount(t)
	for _, s := range []status.BridgeState{
		state(status.StateTransientDisconnect, string(igconnector.DGWConnectionError)),
		state(status.StateConnecting, ""),
		state(status.StateConnected, ""),
	} {
		a.net.SetState(s)
		a.settle(t)
	}
	halted, _ := a.e.Halted()
	assert.False(t, halted)
	assert.False(t, a.recorded())
}

func TestRateLimitedSendHalts(t *testing.T) {
	a := newAccount(t)
	chat := a.chat(t)
	a.net.FailSendsWith(httpclient.ErrRateLimited)
	_, err := a.e.Send(ctx, chat, "x")
	require.NoError(t, err)
	a.waitHalted(t, "rate-limited")
	assert.True(t, a.recorded())
}

// Instagram answers a message it will not take like this, and an account it
// restricts too.
func TestRestrictedContentHaltsAndSendIsRejected(t *testing.T) {
	a := newAccount(t)
	chat := a.chat(t)
	a.net.FailSendsWith(types.ErrContentUnavailable)
	_, err := a.e.Send(ctx, chat, "x")
	require.NoError(t, err)
	require.Eventually(t, func() bool {
		is, code := a.e.Halted()
		return is && (code == "restricted" || code == "send-rejected")
	}, 5*time.Second, 10*time.Millisecond)
	assert.True(t, a.recorded())
}

func TestHaltSurvivesRestart(t *testing.T) {
	a := newAccount(t)
	a.net.SetState(state(status.StateBadCredentials, string(igconnector.IGChallengeRequired)))
	a.waitHalted(t, string(igconnector.IGChallengeRequired))
	connects := a.net.Connects()
	a.e.Close()

	b := openAccount(t, a.dir, a.net)
	halted, code := b.e.Halted()
	assert.True(t, halted)
	assert.Equal(t, string(igconnector.IGChallengeRequired), code)
	assert.Equal(t, connects, a.net.Connects(), "no new connect")
}

// Messenger and Instagram run side by side: a warning on one stops that one.
func TestInstagramHaltLeavesMessengerRunning(t *testing.T) {
	ig := newAccount(t)
	messenger := fakenet.New()
	me, err := core.Open(ctx, core.Config{DataDir: t.TempDir(), Key: make([]byte, 32), Network: messenger, ConnectWindow: time.Millisecond})
	require.NoError(t, err)
	t.Cleanup(me.Close)
	<-me.Started()
	require.NoError(t, messenger.AddLogin(ctx))
	messenger.Deliver("c1", "m1", "bob", "hi")
	require.Eventually(t, func() bool { chats, _ := me.Chats(ctx); return len(chats) == 1 }, 5*time.Second, 10*time.Millisecond)

	ig.net.SetState(state(status.StateBadCredentials, string(igconnector.IGChallengeRequired)))
	ig.waitHalted(t, string(igconnector.IGChallengeRequired))

	halted, _ := me.Halted()
	assert.False(t, halted)
	chats, _ := me.Chats(ctx)
	_, err = me.Send(ctx, chats[0].ID, "still works")
	assert.NoError(t, err)
}

func TestGroupCreationErrors(t *testing.T) {
	p := instagram.Profile(instagram.Source)
	assert.True(t, p.NeverLeft(dgw.ErrSocketNotOpen))
	assert.True(t, p.NeverLeft(instameow.ErrClientIsNil))
	assert.False(t, p.NeverLeft(context.DeadlineExceeded))
	assert.False(t, p.NeverLeft(errors.New("boom")))
}

func TestCookieStepGetsTheDesktopUserAgent(t *testing.T) {
	assert.NotEmpty(t, instagram.Profile(instagram.Source).LoginUserAgent)
	assert.Contains(t, instagram.Profile(instagram.Source).LoginUserAgent, "Chrome/")
}
