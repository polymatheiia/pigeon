package core

import (
	"testing"

	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/msgconv"

	"unifiedmessenger/engine/store"
)

// Messenger's own converter makes the lines of a call; the engine turns them into a call entry of the thread.
func TestMessengerCallLinesBecomeCallEntries(t *testing.T) {
	cases := []struct {
		body         string
		video, missd bool
		want         store.Call
	}{
		{"", false, true, store.Call{Missed: true}},
		{"", true, true, store.Call{Video: true, Missed: true}},
		{"Audio call (1:05)", false, false, store.Call{DurationMS: 65_000}},
		{"Video call (1:02:03)", true, false, store.Call{Video: true, DurationMS: 3_723_000}},
		{"Video call (0:00)", true, false, store.Call{Video: true}},
	}
	e, net, _ := loggedIn(t)
	for i, c := range cases {
		chatID := "c" + string(rune('1'+i))
		net.DeliverPart(chatID, "call"+chatID, "bob", msgconv.CallLogToMatrix(c.body, c.video, c.missd))
		var got []store.Message
		eventually(t, func() bool { got = messages(t, e, chatIDOf(t, e, chatID)); return len(got) == 1 })
		require.NotNil(t, got[0].Call, c.body)
		require.Equal(t, c.want, *got[0].Call, c.body)
		require.NotEmpty(t, got[0].Body, "the line stays, for the preview and for search")
	}
}

// chatIDOf is the engine's ID of the chat the network calls name, or "" while there is none.
func chatIDOf(t *testing.T, e *Engine, name string) string {
	t.Helper()
	list, err := e.Chats(ctx)
	require.NoError(t, err)
	for _, c := range list {
		if c.Name == name {
			return c.ID
		}
	}
	return ""
}

func TestAPlainMessageIsNotACall(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "Missed call from my mum, can you ring her?")
	require.Nil(t, messages(t, e, onlyChat(t, e).ID)[0].Call)
}
