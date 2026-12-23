package mobile

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/useragent"
	"go.mau.fi/mautrix-meta/pkg/msgconv"
	"maunium.net/go/mautrix/bridgev2/status"

	"pigeon/engine/core"
	"pigeon/engine/fakenet"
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
	s, err := open(t.TempDir(), make([]byte, 32), make([]byte, 32), events, net)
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
	payload, err := s.Messages(chatID, 0, "")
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

func TestACallEntryReachesTheAppWithItsMarks(t *testing.T) {
	s, net, _, chatID := loggedInWithChat(t)
	net.DeliverPart("c1", "call1", "bob", msgconv.CallLogToMatrix("Video call (2:13)", true, false))
	var calls []object
	require.Eventually(t, func() bool {
		calls = nil
		for _, m := range messages(t, s, chatID) {
			if m["id"] != nil && m["call"] != nil {
				calls = append(calls, m)
			}
		}
		return len(calls) == 1
	}, 5*time.Second, 10*time.Millisecond)
	require.Equal(t, object{"video": true, "durationMS": float64(133_000)}, calls[0]["call"])
	for _, m := range messages(t, s, chatID) {
		if m["body"] == "hello" {
			require.NotContains(t, m, "call", "a text message carries no call")
		}
	}
}

func TestEmptyListsAreArrays(t *testing.T) {
	s, _, _ := openFake(t)

	chats, err := s.Chats()
	require.NoError(t, err)
	require.Equal(t, "[]", chats)
	none, err := s.Messages("!nothing:local", 0, "")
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
	none, err := s.NothingOlder(chatID)
	require.NoError(t, err)
	require.True(t, none)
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

func TestLogInAgainEndsTheHalt(t *testing.T) {
	s, net, _, _ := loggedInWithChat(t)
	net.SetState(status.BridgeState{StateEvent: status.StateBadCredentials, Error: "meta-not-logged-in"})
	require.Eventually(t, func() bool { return s.Halted() == "meta-not-logged-in" }, 5*time.Second, 10*time.Millisecond)
	require.Equal(t, "login", LogInAgainNeeds(s.Halted()))

	_, err := s.LogInAgain("yes", "messenger")
	require.Error(t, err)
	payload, err := s.LogInAgain("I checked the account", "messenger")
	require.Equal(t, "cookies", decode[object](t, payload, err)["type"])
	require.Equal(t, "meta-not-logged-in", s.Halted())
	payload, err = s.SubmitCookies(`{"c_user":"self","xs":"x"}`, fakenet.UserAgent)
	require.Equal(t, "user_input", decode[object](t, payload, err)["type"])
	require.Empty(t, s.Halted())
}

func TestChatsCarryUnreadMuteAndRequest(t *testing.T) {
	s, net, _, _ := loggedInWithChat(t)
	net.AddChat("c2", fakenet.ChatSpec{Direct: true, Request: true, MutedUntil: time.Now().Add(time.Hour)})

	byName := map[string]object{}
	require.Eventually(t, func() bool {
		payload, err := s.Chats()
		for _, chat := range decode[[]object](t, payload, err) {
			byName[chat["name"].(string)] = chat
		}
		return byName["c2"] != nil && byName["c2"]["muted"] == true
	}, 5*time.Second, 10*time.Millisecond)

	for name, want := range map[string]object{
		"c1": {"unread": true, "muted": false, "request": false},
		"c2": {"unread": false, "muted": true, "request": true},
	} {
		for key, value := range want {
			require.Equal(t, value, byName[name][key], "%s of %s", key, name)
		}
	}
}

func TestIncomingMessageEventSaysNotify(t *testing.T) {
	s, _, events, chatID := loggedInWithChat(t)
	messageID := messages(t, s, chatID)[0]["id"]

	require.Eventually(t, func() bool {
		for _, payload := range events.all() {
			event := decode[object](t, payload, nil)
			if event["type"] == "message" && event["messageID"] == messageID {
				return event["notify"] == true
			}
		}
		return false
	}, 5*time.Second, 10*time.Millisecond)
}

func TestAnsweringARequest(t *testing.T) {
	s, net, _ := openFake(t)
	require.NoError(t, net.AddLogin(t.Context()))
	net.AddChat("c1", fakenet.ChatSpec{Direct: true, Request: true})
	net.AddChat("c2", fakenet.ChatSpec{Direct: true, Request: true})
	ids := map[string]string{}
	require.Eventually(t, func() bool {
		payload, err := s.Chats()
		for _, chat := range decode[[]object](t, payload, err) {
			if chat["request"] == true {
				ids[chat["name"].(string)] = chat["id"].(string)
			}
		}
		return len(ids) == 2
	}, 5*time.Second, 10*time.Millisecond)

	require.NoError(t, s.AcceptRequest(ids["c1"]))
	require.Equal(t, []string{"c1"}, net.Accepted())
	require.NoError(t, s.DeleteRequest(ids["c2"]))
	require.Equal(t, []string{"c2"}, net.Deleted())
}

func TestReconnectAndWaitingPassThrough(t *testing.T) {
	s, net, _, _ := loggedInWithChat(t)
	require.False(t, s.Reconnectable())
	require.Zero(t, s.WaitingUntil())
	require.NoError(t, s.Reconnect())

	net.SetState(status.BridgeState{StateEvent: status.StateBadCredentials, Error: "fake-checkpoint"})
	require.Eventually(t, func() bool { return s.Halted() != "" }, 5*time.Second, 10*time.Millisecond)
	require.False(t, s.Reconnectable())
	require.Error(t, s.Reconnect())
	require.Equal(t, "fake-checkpoint", s.Halted())
}

// The real network with no login: nothing is contacted.
func TestOpenWithMessenger(t *testing.T) {
	dir, key := t.TempDir(), make([]byte, 32)
	s, err := Open(dir, key, key, nil)
	require.NoError(t, err)
	chats, err := s.Chats()
	require.NoError(t, err)
	require.Equal(t, "[]", chats)
	s.Close()

	_, err = Open(dir, []byte("short"), key, nil)
	require.Error(t, err)
	s, err = Open(dir, key, key, nil)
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

// picked writes a file the owner picked.
func picked(t *testing.T, content string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "picked.jpg")
	require.NoError(t, os.WriteFile(path, []byte(content), 0o600))
	return path
}

func TestMessagesJSONCarriesMedia(t *testing.T) {
	s, _, _, chatID := loggedInWithChat(t)

	messageID, err := s.SendFile(chatID, picked(t, "picture"), "photo", "image/jpeg", "holiday.jpg", 640, 480, 0)
	require.NoError(t, err)

	var sent object
	for _, msg := range messages(t, s, chatID) {
		if msg["id"] == messageID {
			sent = msg
		}
	}
	media, ok := sent["media"].(object)
	require.True(t, ok, "no media in %v", sent)
	require.Equal(t, "photo", media["kind"])
	require.Equal(t, "holiday.jpg", media["name"])
	require.Equal(t, "image/jpeg", media["mime"])
	require.EqualValues(t, 7, media["size"])
	require.NotEmpty(t, media["path"])
	require.EqualValues(t, 640, media["width"])
	require.EqualValues(t, 480, media["height"])
	require.EqualValues(t, 0, media["durationMS"])
}

func TestTextHasNoMediaKey(t *testing.T) {
	s, _, _, chatID := loggedInWithChat(t)
	_, err := s.Send(chatID, "yo")
	require.NoError(t, err)

	list := messages(t, s, chatID)
	require.Len(t, list, 2)
	for _, msg := range list {
		require.NotContains(t, msg, "media")
	}
}

func TestSendFileClampsWhatTheAppKnows(t *testing.T) {
	for _, test := range []struct {
		name                  string
		width, height, length int64
		wantW, wantH, wantD   float64
	}{
		{"both known", 100, 50, 7000, 100, 50, 7000},
		{"negative", -1, -5, -9, 0, 0, 0},
		{"one side only", 100, 0, 3, 0, 0, 3},
		{"one negative side", 100, -1, 0, 0, 0, 0},
	} {
		t.Run(test.name, func(t *testing.T) {
			s, _, _, chatID := loggedInWithChat(t)
			messageID, err := s.SendFile(chatID, picked(t, "x"), "voice", "audio/ogg", "v.ogg", test.width, test.height, test.length)
			require.NoError(t, err)
			for _, msg := range messages(t, s, chatID) {
				if msg["id"] == messageID {
					media := msg["media"].(object)
					require.Equal(t, test.wantW, media["width"])
					require.Equal(t, test.wantH, media["height"])
					require.Equal(t, test.wantD, media["durationMS"])
				}
			}
		})
	}
}

func TestFetchOfACachedFileReturnsItsPath(t *testing.T) {
	s, _, _, chatID := loggedInWithChat(t)
	messageID, err := s.SendFile(chatID, picked(t, "picture"), "photo", "image/jpeg", "a.jpg", 0, 0, 0)
	require.NoError(t, err)

	path, err := s.Fetch(messageID)

	require.NoError(t, err)
	content, err := s.engine.Files().ReadFile(path)
	require.NoError(t, err)
	require.Equal(t, "picture", string(content))
	s.Cancel(messageID)
}

func TestProgressEvent(t *testing.T) {
	s, _, events, _ := loggedInWithChat(t)
	s.fetch = func(_ context.Context, messageID string, progress func(done, total int64)) (string, error) {
		progress(3, 10)
		progress(10, 0)
		return "/cached/file", nil
	}

	path, err := s.Fetch("$f1")

	require.NoError(t, err)
	require.Equal(t, "/cached/file", path)
	var got []object
	for _, payload := range events.all() {
		if event := decode[object](t, payload, nil); event["type"] == "progress" {
			got = append(got, event)
		}
	}
	require.Equal(t, []object{
		{"type": "progress", "chatID": "", "messageID": "$f1", "status": "3/10", "detail": ""},
		{"type": "progress", "chatID": "", "messageID": "$f1", "status": "10/0", "detail": ""},
	}, got)
}

func progressStatuses(t *testing.T, events *listener) []string {
	t.Helper()
	var got []string
	for _, payload := range events.all() {
		if event := decode[object](t, payload, nil); event["type"] == "progress" {
			got = append(got, event["status"].(string))
		}
	}
	return got
}

func TestProgressFloodEmitsFewEventsAndTheLast(t *testing.T) {
	s, _, events, _ := loggedInWithChat(t)
	clock := time.Unix(1000, 0)
	s.now = func() time.Time { return clock }
	s.fetch = func(_ context.Context, _ string, progress func(done, total int64)) (string, error) {
		// 1000 callbacks over two seconds.
		for i := int64(1); i <= 1000; i++ {
			clock = clock.Add(2 * time.Millisecond)
			progress(i, 1000)
		}
		return "/cached/file", nil
	}

	_, err := s.Fetch("$f1")

	require.NoError(t, err)
	got := progressStatuses(t, events)
	require.Equal(t, "1000/1000", got[len(got)-1], "the last one is always sent")
	require.GreaterOrEqual(t, len(got), 6)
	require.LessOrEqual(t, len(got), 12, "about four a second")
}

func TestProgressHeldBackIsSentWhenTheFetchEnds(t *testing.T) {
	s, _, events, _ := loggedInWithChat(t)
	clock := time.Unix(1000, 0)
	s.now = func() time.Time { return clock }
	s.fetch = func(_ context.Context, _ string, progress func(done, total int64)) (string, error) {
		progress(1, 10)
		clock = clock.Add(time.Millisecond)
		progress(2, 10)
		clock = clock.Add(time.Millisecond)
		progress(10, 10)
		return "", errors.New("cut off")
	}

	_, err := s.Fetch("$f1")

	require.Error(t, err)
	require.Equal(t, []string{"1/10", "10/10"}, progressStatuses(t, events))
}

func TestFetchFailureComesBack(t *testing.T) {
	s, _, _, _ := loggedInWithChat(t)
	_, err := s.Fetch("$nothing")
	require.Error(t, err)
}

func TestRetrySendsAFailedFileOnce(t *testing.T) {
	s, net, _, chatID := loggedInWithChat(t)
	net.FailSends(true)
	messageID, err := s.SendFile(chatID, picked(t, "picture"), "photo", "image/jpeg", "a.jpg", 0, 0, 0)
	require.NoError(t, err)
	net.FailSends(false)

	again, err := s.Retry(messageID)

	require.NoError(t, err)
	require.NotEmpty(t, again)
	require.Len(t, net.Files(), 1)
}

func TestSearchAndStartChat(t *testing.T) {
	s, net, _ := openFake(t)
	require.NoError(t, net.AddLogin(t.Context()))
	net.SetPeople(fakenet.Person{ID: "101", Name: "Alice Example"})

	payload, err := s.Search("alice")
	people := decode[[]object](t, payload, err)
	require.Equal(t, []object{{"id": "101", "name": "Alice Example"}}, people)

	chatID, err := s.StartChat("101")
	require.NoError(t, err)
	chats := decode[[]object](t, mustString(t)(s.Chats()), nil)
	require.Len(t, chats, 1)
	require.Equal(t, chatID, chats[0]["id"])
}

func mustString(t *testing.T) func(string, error) string {
	return func(value string, err error) string {
		t.Helper()
		require.NoError(t, err)
		return value
	}
}

func TestEmptySearchIsAnArray(t *testing.T) {
	s, net, _ := openFake(t)
	require.NoError(t, net.AddLogin(t.Context()))
	payload, err := s.Search("  ")
	require.NoError(t, err)
	require.Equal(t, "[]", payload)
}

func TestCreateGroupTakesAJSONList(t *testing.T) {
	s, net, _ := openFake(t)
	require.NoError(t, net.AddLogin(t.Context()))
	net.SetPeople(fakenet.Person{ID: "101", Name: "Alice Example"}, fakenet.Person{ID: "102", Name: "Bogdan Example"})
	_, err := s.Search("example")
	require.NoError(t, err)

	_, err = s.CreateGroup("Trip", "not json")
	require.Error(t, err)
	require.NotContains(t, err.Error(), "not json")
	require.Empty(t, net.Groups())

	chatID, err := s.CreateGroup("Trip", `["101","102"]`)
	require.NoError(t, err)
	require.NotEmpty(t, chatID)
	require.Equal(t, [][]string{{"101", "102"}}, net.Groups())
}

func TestGroupThatMayExistHasAStablePrefix(t *testing.T) {
	s, net, _ := openFake(t)
	require.NoError(t, net.AddLogin(t.Context()))
	net.SetPeople(fakenet.Person{ID: "101", Name: "Alice Example"}, fakenet.Person{ID: "102", Name: "Bogdan Example"})
	_, err := s.Search("example")
	require.NoError(t, err)
	net.FailCreates(context.DeadlineExceeded)

	_, err = s.CreateGroup("Trip", `["101","102"]`)
	require.Error(t, err)
	require.True(t, strings.HasPrefix(err.Error(), GroupMaybeCreated), err.Error())

	// Other failures do not carry it.
	require.NotContains(t, groupError(core.ErrGroupNeeds).Error(), GroupMaybeCreated)
	require.NoError(t, groupError(nil))
}
