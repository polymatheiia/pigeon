package mobile

import (
	"encoding/json"
	"fmt"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/useragent"
	"maunium.net/go/mautrix/bridgev2/status"

	"unifiedmessenger/engine/fakenet"
)

const (
	cookieSecret = "SECRET-SESSION-COOKIE"
	cookiesJSON  = `{"c_user":"SECRET-USER-COOKIE","xs":"SECRET-SESSION-COOKIE"}`
)

type listener struct {
	mu       sync.Mutex
	payloads []string
}

func (l *listener) OnEvent(payload string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	l.payloads = append(l.payloads, payload)
}

func (l *listener) all() []string {
	l.mu.Lock()
	defer l.mu.Unlock()
	return append([]string(nil), l.payloads...)
}

func openFake(t *testing.T) (*Session, *fakenet.Network, *listener) {
	t.Helper()
	net, events := fakenet.New(), &listener{}
	s, err := open(t.TempDir(), make([]byte, 32), events, net)
	require.NoError(t, err)
	t.Cleanup(s.Close)
	<-s.engine.Started()
	return s, net, events
}

func decode[T any](t *testing.T, payload string, err error) T {
	t.Helper()
	require.NoError(t, err)
	var out T
	require.NoError(t, json.Unmarshal([]byte(payload), &out))
	return out
}

type object = map[string]any

// loggedInWithChat returns a session with one delivered message.
func loggedInWithChat(t *testing.T) (*Session, *fakenet.Network, *listener, string) {
	t.Helper()
	s, net, events := openFake(t)
	require.NoError(t, net.AddLogin(t.Context()))
	net.Deliver("c1", "m1", "bob", "hello")
	var chats []object
	require.Eventually(t, func() bool {
		payload, err := s.Chats()
		chats = decode[[]object](t, payload, err)
		return len(chats) == 1 && chats[0]["preview"] == "hello"
	}, 5*time.Second, 10*time.Millisecond)
	return s, net, events, chats[0]["id"].(string)
}

func messages(t *testing.T, s *Session, chatID string) []object {
	t.Helper()
	payload, err := s.Messages(chatID, 0)
	return decode[[]object](t, payload, err)
}

func TestDeliveredMessageReachesTheApp(t *testing.T) {
	s, _, events, chatID := loggedInWithChat(t)

	payload, err := s.Chats()
	chat := decode[[]object](t, payload, err)[0]
	require.Equal(t, "c1", chat["name"])
	require.Equal(t, "fake", chat["network"])
	require.IsType(t, false, chat["isGroup"])
	require.NotZero(t, chat["lastActivityMS"])
	require.Contains(t, chat, "accountID")

	msg := messages(t, s, chatID)[0]
	require.Equal(t, "hello", msg["body"])
	require.Equal(t, chatID, msg["chatID"])
	require.Equal(t, false, msg["fromMe"])
	require.NotZero(t, msg["timestampMS"])
	for _, key := range []string{"id", "senderID", "senderName", "status"} {
		require.Contains(t, msg, key)
	}

	require.Eventually(t, func() bool {
		for _, payload := range events.all() {
			event := decode[object](t, payload, nil)
			if event["type"] == "message" && event["chatID"] == chatID && event["messageID"] == msg["id"] {
				return true
			}
		}
		return false
	}, 5*time.Second, 10*time.Millisecond)
}

func TestEmptyListsAreArrays(t *testing.T) {
	s, _, _ := openFake(t)

	chats, err := s.Chats()
	require.NoError(t, err)
	require.Equal(t, "[]", chats)
	none, err := s.Messages("!nothing:local", 0)
	require.NoError(t, err)
	require.Equal(t, "[]", none)
}

func TestLoginThroughJSON(t *testing.T) {
	s, net, _ := openFake(t)

	payload, err := s.StartLogin("messenger")
	step := decode[object](t, payload, err)
	require.Equal(t, "cookies", step["type"])
	require.Equal(t, "https://fake.test/", step["url"])
	require.Equal(t, fakenet.UserAgent, step["userAgent"])
	require.NotEmpty(t, step["waitForURLPattern"])
	require.Equal(t, object{"id": "c_user", "name": "c_user", "domain": "fake.test", "required": true},
		step["cookies"].([]any)[0])
	require.Equal(t, []any{}, step["fields"])

	payload, err = s.SubmitCookies(cookiesJSON, fakenet.UserAgent)
	step = decode[object](t, payload, err)
	require.Equal(t, "user_input", step["type"])
	require.Equal(t, []any{}, step["cookies"])
	field := step["fields"].([]any)[0].(object)
	require.Equal(t, "history", field["id"])
	require.Equal(t, []any{"restore", "skip"}, field["options"])
	agent, cookies := net.LoginRequest()
	require.Equal(t, fakenet.UserAgent, agent)
	require.Equal(t, cookieSecret, cookies["xs"])

	payload, err = s.SubmitInput(`{"history":"restore"}`)
	step = decode[object](t, payload, err)
	field = step["fields"].([]any)[0].(object)
	require.Equal(t, "pin", field["id"])
	require.Equal(t, []any{}, field["options"])
	done, err := s.HistorySetUp()
	require.NoError(t, err)
	require.False(t, done)

	payload, err = s.SubmitInput(`{"pin":"` + fakenet.PIN + `"}`)
	require.Equal(t, "complete", decode[object](t, payload, err)["type"])
	done, err = s.HistorySetUp()
	require.NoError(t, err)
	require.True(t, done)
}

func TestBadPayloadStaysInTheApp(t *testing.T) {
	s, net, _ := openFake(t)
	_, err := s.StartLogin("messenger")
	require.NoError(t, err)

	for _, payload := range []string{`{"xs":123456789}`, cookieSecret, ""} {
		_, err = s.SubmitCookies(payload, fakenet.UserAgent)
		require.Error(t, err)
		require.NotContains(t, err.Error(), "123456789")
		require.NotContains(t, err.Error(), cookieSecret)
		_, err = s.SubmitInput(payload)
		require.Error(t, err)
		require.NotContains(t, err.Error(), "123456789")
		require.NotContains(t, err.Error(), cookieSecret)
	}
	require.Zero(t, net.CookieCalls())
	require.Empty(t, s.Halted())
}

func TestSendReadAndLoadOlder(t *testing.T) {
	s, net, _, chatID := loggedInWithChat(t)

	require.NoError(t, s.MarkRead(chatID))
	require.Eventually(t, func() bool { return len(net.ReadReceipts()) == 1 }, 5*time.Second, 10*time.Millisecond)

	messageID, err := s.Send(chatID, "yo")
	require.NoError(t, err)
	require.Equal(t, []string{"yo"}, net.Sent())
	sent := messages(t, s, chatID)[1]
	require.Equal(t, messageID, sent["id"])
	require.Equal(t, "sent", sent["status"])

	net.EndHistory("c1")
	atStart, err := s.LoadOlder(chatID)
	require.NoError(t, err)
	require.False(t, atStart)
	require.Len(t, messages(t, s, chatID), 4)
	atStart, err = s.LoadOlder(chatID)
	require.NoError(t, err)
	require.True(t, atStart)
}

func TestHaltAndResume(t *testing.T) {
	s, net, _, _ := loggedInWithChat(t)
	require.Empty(t, s.Halted())

	net.SetState(status.BridgeState{StateEvent: status.StateBadCredentials, Error: "fake-checkpoint"})
	require.Eventually(t, func() bool { return s.Halted() == "fake-checkpoint" }, 5*time.Second, 10*time.Millisecond)

	require.Error(t, s.Resume("yes"))
	require.Equal(t, "fake-checkpoint", s.Halted())
	require.NoError(t, s.Resume("I checked the account"))
	require.Empty(t, s.Halted())
}

// The real network with no login: nothing is contacted.
func TestOpenWithMessenger(t *testing.T) {
	dir, key := t.TempDir(), make([]byte, 32)
	s, err := Open(dir, key, nil)
	require.NoError(t, err)
	chats, err := s.Chats()
	require.NoError(t, err)
	require.Equal(t, "[]", chats)
	s.Close()

	_, err = Open(dir, []byte("short"), nil)
	require.Error(t, err)
	s, err = Open(dir, key, nil)
	require.NoError(t, err)
	s.Close()
}

func TestLoggedIn(t *testing.T) {
	s, net, _ := openFake(t)
	in, err := s.LoggedIn()
	require.NoError(t, err)
	require.False(t, in)

	require.NoError(t, net.AddLogin(t.Context()))
	in, err = s.LoggedIn()
	require.NoError(t, err)
	require.True(t, in)
}

// The web login has to announce itself the way the network's requests do.
func TestClientHintsMatchTheNetwork(t *testing.T) {
	hints := decode[object](t, ClientHints(), nil)

	require.Equal(t, useragent.SecCHUserAgent, brands(hints["brands"], "majorVersion"))
	require.Equal(t, useragent.SecCHFullVersionList, brands(hints["brands"], "fullVersion"))
	require.Equal(t, useragent.OSName, hints["platform"])
	require.Equal(t, useragent.OSVersion, hints["platformVersion"])
	require.Equal(t, useragent.ChromeVersionFull, hints["fullVersion"])
	require.Equal(t, false, hints["mobile"])
	require.Equal(t, "", hints["model"])
}

// brands writes the list the way the header does.
func brands(list any, version string) string {
	var parts []string
	for _, item := range list.([]any) {
		brand := item.(object)
		parts = append(parts, fmt.Sprintf(`"%s";v="%s"`, brand["brand"], brand[version]))
	}
	return strings.Join(parts, ", ")
}
