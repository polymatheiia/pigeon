package mobile

import (
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/connector"
	"maunium.net/go/mautrix/bridgev2/status"

	"pigeon/engine/core"
	"pigeon/engine/fakeig"
	"pigeon/engine/fakenet"
	"pigeon/engine/instagram"
	"pigeon/engine/store"
)

// account is one of two engines of a kind that run side by side.
type account struct {
	s       *Session
	net     *fakenet.Network
	events  *listener
	network string // its events' tag
}

func openAccount(t *testing.T, network string) account {
	t.Helper()
	a := account{events: &listener{}, network: network}
	var s *Session
	var err error
	switch {
	case strings.HasPrefix(network, "instagram"):
		fake := fakeig.New()
		a.net = fake.Network
		s, err = openWith(t.TempDir(), make([]byte, 32), make([]byte, 32), a.events, fake, instagram.Profile(network))
	case network == "messenger":
		a.net = fakenet.New()
		s, err = open(t.TempDir(), make([]byte, 32), make([]byte, 32), a.events, a.net)
	default:
		a.net = fakenet.New()
		s, err = openWith(t.TempDir(), make([]byte, 32), make([]byte, 32), a.events, a.net, core.MessengerProfile(network))
	}
	require.NoError(t, err)
	t.Cleanup(s.Close)
	<-s.engine.Started()
	require.NoError(t, a.net.AddLogin(t.Context()))
	a.s = s
	return a
}

// preview waits until the account's only chat shows the text, and returns it.
func (a account) preview(t *testing.T, text string) object {
	t.Helper()
	var chat object
	require.Eventually(t, func() bool {
		payload, err := a.s.Chats()
		chats := decode[[]object](t, payload, err)
		if len(chats) != 1 || chats[0]["preview"] != text {
			return false
		}
		chat = chats[0]
		return true
	}, 5*time.Second, 10*time.Millisecond, a.network)
	return chat
}

// notices is how many of the chat's lines say that a key changed.
func (a account) notices(t *testing.T, chatID string) (n int) {
	t.Helper()
	for _, m := range messages(t, a.s, chatID) {
		if m["notice"] == store.NoticeKeyChanged {
			n++
		}
	}
	return n
}

func TestTwoAccountsOfAKindShareNothing(t *testing.T) {
	for kind, names := range map[string][2]string{
		"messenger": {"messenger", "messenger2"},
		"instagram": {"instagram", "instagram2"},
	} {
		t.Run(kind, func(t *testing.T) {
			one, two := openAccount(t, names[0]), openAccount(t, names[1])
			// The same chat and message IDs on both.
			one.net.Deliver("c1", "m1", "bob", "for one")
			two.net.Deliver("c1", "m1", "bob", "for two")
			first, second := one.preview(t, "for one")["id"].(string), two.preview(t, "for two")["id"].(string)

			// Read state.
			require.NoError(t, one.s.MarkRead(first))
			assert.Equal(t, false, one.preview(t, "for one")["unread"])
			assert.Equal(t, true, two.preview(t, "for two")["unread"])
			two.net.ListChat("c2", connector.ThreadReadState{LastActivityMS: 5_000})
			require.Eventually(t, func() bool {
				payload, err := two.s.Chats()
				return len(decode[[]object](t, payload, err)) == 2
			}, 5*time.Second, 10*time.Millisecond)
			one.preview(t, "for one")

			// Key change notices.
			one.net.ChangeKey("c1", false, time.Now().Add(time.Second))
			require.Eventually(t, func() bool { return one.notices(t, first) == 1 }, 5*time.Second, 10*time.Millisecond)
			assert.Zero(t, two.notices(t, second))

			// Events and their tags.
			for _, a := range []account{one, two} {
				other := map[string]string{names[0]: "for two", names[1]: "for one"}[a.network]
				require.NotEmpty(t, a.events.all())
				for _, payload := range a.events.all() {
					assert.NotContains(t, payload, other)
					if a.network == "messenger" {
						assert.NotContains(t, payload, `"network"`)
					} else {
						assert.Contains(t, payload, `"network":"`+a.network+`"`)
					}
				}
			}

			// Halts.
			one.net.SetState(status.BridgeState{StateEvent: status.StateBadCredentials, Error: "fb-checkpoint"})
			require.Eventually(t, func() bool { return one.s.Halted() != "" }, 5*time.Second, 10*time.Millisecond)
			assert.Equal(t, "", two.s.Halted())
			_, err := two.s.Send(second, "still sending")
			require.NoError(t, err)

			// Log out leaves the other logged in with its chats.
			// Halted, it cannot tell the network, and says so; the phone is cleared.
			_, err = one.s.LogOut("log out and delete the chats here")
			require.NoError(t, err)
			gone, err := one.s.LoggedIn()
			require.NoError(t, err)
			assert.False(t, gone)
			assert.Equal(t, "", two.s.Halted())
			in, err := two.s.LoggedIn()
			require.NoError(t, err)
			assert.True(t, in)
			payload, err := two.s.Chats()
			assert.NotEmpty(t, decode[[]object](t, payload, err))

			// So does closing one.
			one.s.Close()
			two.net.Deliver("c1", "m2", "bob", "after")
			require.Eventually(t, func() bool {
				payload, err := two.s.Chats()
				return err == nil && strings.Contains(payload, `"preview":"after"`)
			}, 5*time.Second, 10*time.Millisecond)
		})
	}
}

// The real connectors of the accounts start side by side, which the race
// detector watches: what the libraries keep for the whole process is in reach of
// all of them. No request is made: nobody is logged in.
func TestRealAccountsOpenSideBySide(t *testing.T) {
	var wait sync.WaitGroup
	for source, open := range map[string]opener{
		"messenger2": OpenMessenger, "messenger3": OpenMessenger,
		"instagram": OpenInstagram, "instagram2": OpenInstagram,
		"whatsapp1": OpenWhatsApp, "whatsapp2": OpenWhatsApp,
	} {
		dir := t.TempDir()
		wait.Add(1)
		go func() {
			defer wait.Done()
			s, err := open(dir, make([]byte, 32), make([]byte, 32), source, nil)
			if assert.NoError(t, err, source) {
				<-s.engine.Started()
				s.Close()
			}
		}()
	}
	wait.Wait()
}
