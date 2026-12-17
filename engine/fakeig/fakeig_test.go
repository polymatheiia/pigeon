package fakeig_test

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/igconnector"

	"unifiedmessenger/engine/core"
	"unifiedmessenger/engine/fakeig"
	"unifiedmessenger/engine/fakenet"
	"unifiedmessenger/engine/store"
)

var ctx = context.Background()

func open(t *testing.T, network core.Config) *core.Engine {
	t.Helper()
	network.DataDir, network.Key = t.TempDir(), make([]byte, 32)
	network.ConnectWindow, network.HistoryDelaySeconds = time.Millisecond, 1
	e, err := core.Open(ctx, network)
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	return e
}

func loggedIn(t *testing.T) (*core.Engine, *fakeig.Network) {
	t.Helper()
	net := fakeig.New()
	e := open(t, core.Config{Network: net})
	require.NoError(t, net.AddLogin(ctx))
	return e, net
}

func onlyChat(t *testing.T, e *core.Engine) store.Chat {
	t.Helper()
	var list []store.Chat
	require.Eventually(t, func() bool {
		var err error
		list, err = e.Chats(ctx)
		return err == nil && len(list) == 1
	}, 5*time.Second, 10*time.Millisecond)
	return list[0]
}

func TestDeliverStoresAChat(t *testing.T) {
	e, net := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	chat := onlyChat(t, e)
	assert.Equal(t, "instagram", chat.Network)
}

func TestCookieFlowGivesNoHistoryStep(t *testing.T) {
	net := fakeig.New()
	e := open(t, core.Config{Network: net})

	step, err := e.StartLogin(ctx, igconnector.FlowIDCookies)
	require.NoError(t, err)
	require.Equal(t, "cookies", step.Type)
	assert.Equal(t, "", step.UserAgent, "as upstream: the engine's profile names one")

	done, err := e.SubmitCookies(ctx, map[string]string{"sessionid": "s", "csrftoken": "c", "ds_user_id": "1"}, "UA")
	require.NoError(t, err)
	assert.Equal(t, "complete", done.Type)
	in, err := e.LoggedIn(ctx)
	require.NoError(t, err)
	assert.True(t, in)
	agent, cookies := net.LoginRequest()
	assert.Equal(t, "UA", agent)
	assert.Equal(t, "s", cookies["sessionid"])
	assert.Equal(t, 1, net.CookieCalls())
}

func TestMessengerFlowIsNotOffered(t *testing.T) {
	e := open(t, core.Config{Network: fakeig.New()})
	_, err := e.StartLogin(ctx, "messenger")
	assert.Error(t, err)
}

func send(t *testing.T, e *core.Engine, chatID, kind, mime string, size int64) error {
	t.Helper()
	path := filepath.Join(t.TempDir(), "f")
	f, err := os.Create(path)
	require.NoError(t, err)
	require.NoError(t, f.Truncate(size))
	require.NoError(t, f.Close())
	_, err = e.SendFile(ctx, chatID, path, kind, mime, "f", store.MediaInfo{})
	return err
}

// The limits are the connector's own.
func TestCapabilitiesAreInstagrams(t *testing.T) {
	e, net := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	chat := onlyChat(t, e)

	require.NoError(t, send(t, e, chat.ID, "photo", "image/jpeg", 25_000_000))
	assert.ErrorIs(t, send(t, e, chat.ID, "photo", "image/jpeg", 25_000_001), core.ErrTooLarge)
	// Voice is sent as audio/mp4, which the chat takes without conversion.
	require.NoError(t, send(t, e, chat.ID, "voice", "audio/mp4", 10))
	require.Eventually(t, func() bool { return len(net.Files()) == 2 }, 5*time.Second, 10*time.Millisecond)
	files := net.Files()
	assert.False(t, files[0].Voice)
	assert.True(t, files[1].Voice)
}

func TestTextOverTheLimitIsRefusedBeforeSending(t *testing.T) {
	e, net := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	chat := onlyChat(t, e)

	long := strings.Repeat("a", 1001)
	_, err := e.Send(ctx, chat.ID, long)
	assert.ErrorIs(t, err, core.ErrTooLong)
	assert.Equal(t, 0, net.Attempts())
	// Counted in characters, not bytes.
	_, err = e.Send(ctx, chat.ID, strings.Repeat("ż", 1000))
	assert.NoError(t, err)
}

func TestMessengerFakeUnchanged(t *testing.T) {
	net := fakenet.New()
	e := open(t, core.Config{Network: net})
	_, err := e.StartLogin(ctx, "instagram")
	assert.Error(t, err)
	step, err := e.StartLogin(ctx, "messenger")
	require.NoError(t, err)
	assert.Equal(t, fakenet.UserAgent, step.UserAgent)
}

func TestDeliverShareHasAnExternalURL(t *testing.T) {
	e, net := loggedIn(t)
	net.DeliverShare("c1", "m1", "bob", "A reel", "https://www.instagram.com/reel/abc/")
	chat := onlyChat(t, e)
	var list []store.Message
	require.Eventually(t, func() bool {
		list, _ = e.Messages(ctx, chat.ID, 0, "")
		return len(list) == 1
	}, 5*time.Second, 10*time.Millisecond)
	assert.Contains(t, list[0].Body, "A reel")
	assert.Contains(t, list[0].Body, "https://www.instagram.com/reel/abc/")
}
