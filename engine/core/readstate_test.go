package core

import (
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/connector"

	"pigeon/engine/fakenet"
)

func hourAgo() int64 { return time.Now().Add(-time.Hour).UnixMilli() }

// A first login lists the chats without their messages: the unread ones must show
// as unread all the same, and nothing is asked of the network for it.
func TestAChatThatIsUnreadAtTheFirstLoginIsUnreadHere(t *testing.T) {
	for name, test := range map[string]struct {
		state  connector.ThreadReadState
		unread bool
	}{
		"unread":             {connector.ThreadReadState{LastActivityMS: hourAgo(), ReadUpToMS: hourAgo() - 5000}, true},
		"never opened":       {connector.ThreadReadState{LastActivityMS: hourAgo()}, true},
		"read":               {connector.ThreadReadState{LastActivityMS: 1000, ReadUpToMS: 1000}, false},
		"the owner was last": {connector.ThreadReadState{LastActivityMS: 1000, ReadUpToMS: 10, Quiet: true}, false},
		"nothing in it":      {connector.ThreadReadState{}, false},
	} {
		t.Run(name, func(t *testing.T) {
			e, net, _ := loggedIn(t)
			net.ListChat("c1", test.state)
			require.Equal(t, test.unread, onlyChat(t, e).Unread)
			require.Zero(t, net.FetchCount("c1"))
		})
	}
}

// The network lists its chats again after a reconnect: one that was opened here
// stays read until something new comes.
func TestAnOpenedChatWithoutMessagesStaysReadWhenListedAgain(t *testing.T) {
	e, net, _ := loggedIn(t)
	old := connector.ThreadReadState{LastActivityMS: hourAgo()}
	net.ListChat("c1", old)
	require.NoError(t, e.MarkRead(ctx, onlyChat(t, e).ID))
	net.ListChat("c1", old)
	require.False(t, onlyChat(t, e).Unread)

	net.ListChat("c1", connector.ThreadReadState{LastActivityMS: time.Now().Add(time.Minute).UnixMilli()})
	require.True(t, onlyChat(t, e).Unread)
}

func TestReadingElsewhereClearsAChatWithoutMessages(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.ListChat("c1", connector.ThreadReadState{LastActivityMS: hourAgo()})
	require.True(t, onlyChat(t, e).Unread)
	net.ListChat("c1", connector.ThreadReadState{ReadUpToMS: time.Now().UnixMilli()})
	require.False(t, onlyChat(t, e).Unread)
}

// With messages stored, they and the receipts decide.
func TestTheListingLeavesAChatWithMessagesAlone(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.AddChat("c1", fakenet.ChatSpec{})
	net.Deliver("c1", "m1", "bob", "hi")
	net.ListChat("c1", connector.ThreadReadState{LastActivityMS: 1000, ReadUpToMS: 1000})
	require.True(t, onlyChat(t, e).Unread)
	require.NoError(t, e.MarkRead(ctx, onlyChat(t, e).ID))
	net.ListChat("c1", connector.ThreadReadState{LastActivityMS: time.Now().Add(time.Minute).UnixMilli()})
	require.False(t, onlyChat(t, e).Unread)
}
