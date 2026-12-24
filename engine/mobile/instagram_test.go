package mobile

import (
	"strings"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/useragent"

	"pigeon/engine/fakeig"
	"pigeon/engine/fakenet"
	"pigeon/engine/instagram"
)

func openIG(t *testing.T) (*Session, *fakeig.Network, *listener) {
	t.Helper()
	net, events := fakeig.New(), &listener{}
	s, err := openWith(t.TempDir(), make([]byte, 32), make([]byte, 32), events, net, instagram.Profile(Instagram))
	require.NoError(t, err)
	t.Cleanup(s.Close)
	<-s.engine.Started()
	return s, net, events
}

func TestOpenInstagramHasNobodyLoggedIn(t *testing.T) {
	// The real connector opens, and makes no request.
	s, err := OpenInstagram(t.TempDir(), make([]byte, 32), make([]byte, 32), Instagram, nil)
	require.NoError(t, err)
	defer s.Close()
	in, err := s.LoggedIn()
	require.NoError(t, err)
	assert.False(t, in)
	assert.Equal(t, "", s.AccountName())
	assert.Equal(t, "instagram", Instagram)
}

func TestInstagramLoginIsACookieStepWithTheUserAgent(t *testing.T) {
	s, net, _ := openIG(t)
	step := decodeStep(t)(s.StartLogin("instagram"))
	assert.Equal(t, "cookies", step["type"])
	assert.Equal(t, useragent.UserAgent, step["userAgent"])
	var names []string
	for _, c := range step["cookies"].([]any) {
		names = append(names, c.(object)["id"].(string))
	}
	assert.ElementsMatch(t, []string{"sessionid", "csrftoken", "ds_user_id"}, names)
	assert.Zero(t, net.CookieCalls())

	done := decodeStep(t)(s.SubmitCookies(`{"sessionid":"s","csrftoken":"c","ds_user_id":"1"}`, "UA"))
	assert.Equal(t, "complete", done["type"])
	in, err := s.LoggedIn()
	require.NoError(t, err)
	assert.True(t, in)
}

func TestInstagramEventsAreTagged(t *testing.T) {
	s, net, events := openIG(t)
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
		assert.Contains(t, payload, `"network":"instagram"`)
	}
	payload, err := s.Chats()
	require.NoError(t, err)
	assert.Contains(t, payload, "hello")
}

func TestInstagramRequestsGoThroughTheSession(t *testing.T) {
	s, net, _ := openIG(t)
	require.NoError(t, net.AddLogin(t.Context()))
	net.AddChat("r1", fakenet.ChatSpec{Direct: true, Request: true})
	net.Deliver("r1", "m1", "eve", "hi")
	var chat object
	require.Eventually(t, func() bool {
		payload, err := s.Chats()
		list := decode[[]object](t, payload, err)
		if len(list) != 1 {
			return false
		}
		chat = list[0]
		return true
	}, 5*time.Second, 10*time.Millisecond)
	assert.Equal(t, true, chat["request"])
	id := chat["id"].(string)

	_, err := s.Send(id, "who?")
	require.Error(t, err)
	require.NoError(t, s.AcceptRequest(id))
	assert.Equal(t, []string{"r1"}, net.Accepted())
}

func TestInstagramShareIsText(t *testing.T) {
	s, net, _ := openIG(t)
	require.NoError(t, net.AddLogin(t.Context()))
	net.DeliverShare("bob", "m1", "bob", "Cat", "https://www.instagram.com/reel/abc/?igsh=x")
	require.Eventually(t, func() bool {
		payload, err := s.Chats()
		return err == nil && strings.Contains(payload, "https://www.instagram.com/reel/abc/")
	}, 5*time.Second, 10*time.Millisecond)
	payload, err := s.Chats()
	require.NoError(t, err)
	assert.NotContains(t, payload, "igsh")
}
