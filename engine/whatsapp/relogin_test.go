package whatsapp_test

import (
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-whatsapp/pkg/connector"
	"maunium.net/go/mautrix/bridgev2/status"

	"pigeon/engine/core"
	"pigeon/engine/whatsapp"
)

const (
	checked = "I checked the account"
	// linkedNumber is the one the fake account is linked as.
	linkedNumber = "+15550100001"
)

// unlinked is an account with one chat that WhatsApp logged out.
func unlinked(t *testing.T, code string) (l *linking, chatID string) {
	t.Helper()
	l = newLinking(t)
	a := &account{e: l.e, net: l.net, dir: l.dir}
	require.NoError(t, l.net.AddLogin(ctx))
	chatID = a.chat(t)
	l.net.SetState(state(status.StateBadCredentials, code))
	a.waitHalted(t, code)
	return l, chatID
}

func (l *linking) askAgain(t *testing.T, number string) (core.Step, error) {
	t.Helper()
	step, err := l.e.LogInAgain(ctx, checked, connector.LoginFlowIDPhone)
	require.NoError(t, err)
	require.Equal(t, "user_input", step.Type)
	return l.e.SubmitInput(ctx, map[string]string{"phone_number": number})
}

func (l *linking) requireHalted(t *testing.T, want string) {
	t.Helper()
	is, code := l.e.Halted()
	require.True(t, is)
	require.Equal(t, want, code)
}

func TestLinkingAgainKeepsTheChatsAndEndsTheHalt(t *testing.T) {
	for _, code := range []status.BridgeStateErrorCode{
		connector.WALoggedOut, connector.WAMainDeviceGone, connector.WAUnknownLogout, connector.WANotLoggedIn,
	} {
		t.Run(string(code), func(t *testing.T) {
			require.Equal(t, "login", whatsapp.Profile("whatsapp1").LogInAgainNeeds(string(code)))
			l, chatID := unlinked(t, string(code))
			connects := l.net.Connects()

			step, err := l.askAgain(t, "+1 555 010 0001")
			require.NoError(t, err)
			require.Equal(t, "display_and_wait", step.Type)
			require.Equal(t, connects, l.net.Connects(), "the dead login was connected")
			// Nothing else runs until the code was entered.
			l.requireHalted(t, string(code))
			_, err = l.e.Send(ctx, chatID, "no")
			require.ErrorIs(t, err, core.ErrHalted)

			l.net.EnterCode()
			step, err = l.e.WaitLogin(ctx)
			require.NoError(t, err)
			require.Equal(t, "complete", step.Type)

			is, _ := l.e.Halted()
			require.False(t, is)
			chats, err := l.e.Chats(ctx)
			require.NoError(t, err)
			require.Len(t, chats, 1)
			require.Equal(t, chatID, chats[0].ID)
			_, err = l.e.Send(ctx, chatID, "back")
			require.NoError(t, err)
			require.Eventually(t, func() bool { return len(l.net.Sent()) == 1 }, 5*time.Second, 10*time.Millisecond)

			l.e.Close()
			again := openLinking(t, l.dir, l.net, l.clk, 0)
			is, _ = again.e.Halted()
			require.False(t, is, "halted again after a restart")
		})
	}
}

// Its chats would land among the first number's.
func TestLinkingAgainRefusesAnotherNumberBeforeTheNetwork(t *testing.T) {
	l, _ := unlinked(t, "wa-logged-out")
	_, err := l.askAgain(t, "+48123456789")
	require.ErrorIs(t, err, core.ErrOtherAccount)
	require.Zero(t, l.net.PairingRequests())
	require.Zero(t, l.slots(t), "a mistake spent an attempt")
	l.requireHalted(t, "wa-logged-out")

	step, err := l.askAgain(t, linkedNumber)
	require.NoError(t, err)
	require.Equal(t, "display_and_wait", step.Type)
}

func TestAnExpiredCodeWhenLinkingAgainCanBeTriedAgain(t *testing.T) {
	l, _ := unlinked(t, "wa-logged-out")
	_, err := l.askAgain(t, linkedNumber)
	require.NoError(t, err)
	l.net.ExpireCode()
	_, err = l.e.WaitLogin(ctx)
	require.ErrorIs(t, err, connector.ErrLoginTimeout)
	require.NotErrorIs(t, err, core.ErrHalted, "the owner would read of an account warning")
	l.requireHalted(t, "wa-logged-out")

	l.clk.advance(61 * time.Second)
	_, err = l.askAgain(t, linkedNumber)
	require.NoError(t, err)
	l.net.EnterCode()
	_, err = l.e.WaitLogin(ctx)
	require.NoError(t, err)
	is, _ := l.e.Halted()
	require.False(t, is)
}

func TestGivingUpLinkingAgainStaysHalted(t *testing.T) {
	l, _ := unlinked(t, "wa-logged-out")
	_, err := l.askAgain(t, linkedNumber)
	require.NoError(t, err)
	l.e.Close()
	again := openLinking(t, l.dir, l.net, l.clk, 0)
	again.requireHalted(t, "wa-logged-out")
}

func TestLinkingAgainDoesNotEndAWarning(t *testing.T) {
	for _, code := range []string{"wa-temporary-ban", "wa-client-outdated", "wa-stream-replaced"} {
		l, _ := unlinked(t, code)
		_, err := l.e.LogInAgain(ctx, checked, connector.LoginFlowIDPhone)
		require.ErrorIs(t, err, core.ErrHalted)
		l.requireHalted(t, code)
	}
}
