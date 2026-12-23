package mobile

import (
	"strings"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-whatsapp/pkg/connector"
	"maunium.net/go/mautrix/bridgev2/status"

	"pigeon/engine/fakewa"
	"pigeon/engine/whatsapp"
)

// openWA opens a session on the fake WhatsApp network, as the given account.
func openWA(t *testing.T, source string) (*Session, *fakewa.Network, *listener) {
	t.Helper()
	net, events := fakewa.New(), &listener{}
	s, err := openWith(t.TempDir(), make([]byte, 32), make([]byte, 32), events, net, whatsapp.Profile(source))
	require.NoError(t, err)
	t.Cleanup(s.Close)
	<-s.engine.Started()
	return s, net, events
}

func TestOpenWhatsAppRejectsOtherSources(t *testing.T) {
	for _, source := range []string{"", "whatsapp", "whatsapp3", "messenger", "WhatsApp1"} {
		s, err := OpenWhatsApp(t.TempDir(), make([]byte, 32), make([]byte, 32), source, nil)
		require.Error(t, err, source)
		assert.Nil(t, s)
	}
	// The real connector opens and has nobody linked.
	s, err := OpenWhatsApp(t.TempDir(), make([]byte, 32), make([]byte, 32), WhatsApp2, nil)
	require.NoError(t, err)
	defer s.Close()
	in, err := s.LoggedIn()
	require.NoError(t, err)
	assert.False(t, in)
}

func TestWhatsAppEventsAreTagged(t *testing.T) {
	s, net, events := openWA(t, "whatsapp2")
	require.NoError(t, net.AddLogin(t.Context()))
	net.Deliver("c1", "m1", "bob", "hello")
	require.Eventually(t, func() bool {
		for _, payload := range events.all() {
			if strings.Contains(payload, `"type":"message"`) {
				return true
			}
		}
		return false
	}, 5*time.Second, 10*time.Millisecond)
	for _, payload := range events.all() {
		assert.Contains(t, payload, `"network":"whatsapp2"`)
	}
	_ = s

	// Messenger's events carry none.
	_, _, messenger, _ := loggedInWithChat(t)
	for _, payload := range messenger.all() {
		assert.NotContains(t, payload, `"network"`)
	}
}

func TestStepJSONHasDisplayFields(t *testing.T) {
	s, net, _ := openWA(t, "whatsapp1")
	first := decodeStep(t)(s.StartLogin(connector.LoginFlowIDPhone))
	assert.Equal(t, "user_input", first["type"])
	assert.Equal(t, "", first["display"], "always present")
	assert.Equal(t, "", first["displayData"])

	second := decodeStep(t)(s.SubmitInput(`{"phone_number":"+48 123 456 789"}`))
	assert.Equal(t, "display_and_wait", second["type"])
	assert.Equal(t, "code", second["display"])
	require.Len(t, net.PairingCodes(), 1)
	assert.Equal(t, net.PairingCodes()[0], second["displayData"])
}

func TestTwoSessionsAreIndependent(t *testing.T) {
	one, net1, _ := openWA(t, "whatsapp1")
	two, net2, _ := openWA(t, "whatsapp2")
	require.NoError(t, net1.AddLogin(t.Context()))
	require.NoError(t, net2.AddLogin(t.Context()))

	net1.SetState(status.BridgeState{StateEvent: status.StateBadCredentials, Error: "wa-temporary-ban"})
	require.Eventually(t, func() bool { return one.Halted() == "wa-temporary-ban" }, 5*time.Second, 10*time.Millisecond)
	assert.Equal(t, "", two.Halted())
	net2.Deliver("c1", "m1", "bob", "still here")
	require.Eventually(t, func() bool {
		payload, err := two.Chats()
		return err == nil && strings.Contains(payload, "still here")
	}, 5*time.Second, 10*time.Millisecond)
}

func TestWaitLoginReturnsComplete(t *testing.T) {
	s, net, _ := openWA(t, "whatsapp1")
	_, err := s.StartLogin(connector.LoginFlowIDPhone)
	require.NoError(t, err)
	_, err = s.SubmitInput(`{"phone_number":"+48123456789"}`)
	require.NoError(t, err)
	net.EnterCode()

	step := decodeStep(t)(s.WaitLogin())
	assert.Equal(t, "complete", step["type"])
	in, err := s.LoggedIn()
	require.NoError(t, err)
	assert.True(t, in)
}

func TestWaitLoginWithoutACodeStepIsAnError(t *testing.T) {
	s, _, _ := openWA(t, "whatsapp1")
	_, err := s.WaitLogin()
	require.Error(t, err)
}

func TestAccountName(t *testing.T) {
	s, net, _ := openWA(t, "whatsapp1")
	assert.Equal(t, "", s.AccountName())
	require.NoError(t, net.AddLogin(t.Context()))
	assert.Equal(t, "+15550100001", s.AccountName())
}

// decodeStep reads the JSON of a call's result.
func decodeStep(t *testing.T) func(string, error) object {
	return func(payload string, err error) object {
		t.Helper()
		return decode[object](t, payload, err)
	}
}
