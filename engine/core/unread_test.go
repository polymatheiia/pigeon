package core

import (
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/table"
	"go.mau.fi/mautrix-meta/pkg/metaid"

	"pigeon/engine/fakenet"
)

// listed returns an engine whose login listed all its chats before this start.
func listed(t *testing.T) (*Engine, *fakenet.Network) {
	t.Helper()
	e, net, dir := loggedIn(t)
	markListed(t, e)
	e.Close()
	return open(t, dir, net, nil), net
}

// markListed records what mautrix-meta does once it has listed all chats.
func markListed(t *testing.T, e *Engine) {
	t.Helper()
	login, err := defaultLogin(ctx, e.br)
	require.NoError(t, err)
	meta := login.Metadata.(*metaid.UserLoginMetadata)
	meta.BackfillCompleted, meta.E2EEBackfillCompleted = true, true
	require.NoError(t, login.Save(ctx))
}

// A message that came while the phone was away marks its chat unread, also when
// nothing of the chat is stored here yet.
func TestAMissedMessageMarksTheChatUnread(t *testing.T) {
	for name, stored := range map[string]bool{"chat with messages": true, "chat with no message here": false} {
		t.Run(name, func(t *testing.T) {
			e, net := listed(t)
			net.AddChat("c1", fakenet.ChatSpec{})
			if stored {
				net.Deliver("c1", "m1", "bob", "hi")
				require.NoError(t, e.MarkRead(ctx, onlyChat(t, e).ID))
			}
			require.False(t, onlyChat(t, e).Unread)

			net.DeliverMissed("c1", "m2", "bob", "are you there?", false)

			require.True(t, onlyChat(t, e).Unread)
			require.Zero(t, net.FetchCount("c1"), "nothing was asked of the network")
		})
	}
}

// The first login lists its chats while the app runs, and the app may run for days
// after that: what a dropped connection missed must not wait for a restart.
func TestAMissedMessageMarksTheChatUnreadOnceTheFirstLoginHasListedItsChats(t *testing.T) {
	defer func(every time.Duration) { listedEvery = every }(listedEvery)
	listedEvery = 10 * time.Millisecond
	e, net, _ := loggedIn(t)
	net.AddChat("c1", fakenet.ChatSpec{})
	net.DeliverMissed("c1", "m1", "bob", "still listing", false)
	require.False(t, onlyChat(t, e).Unread)

	markListed(t, e)
	require.Eventually(t, func() bool {
		net.DeliverMissed("c1", "m2", "bob", "are you there?", false)
		return onlyChat(t, e).Unread
	}, 5*time.Second, 20*time.Millisecond)
}

func TestAMissedMessageReadElsewhereLeavesTheChatRead(t *testing.T) {
	e, net := listed(t)
	net.AddChat("c1", fakenet.ChatSpec{})
	net.DeliverMissed("c1", "m1", "bob", "are you there?", true)
	chat := onlyChat(t, e)
	require.Len(t, messages(t, e, chat.ID), 1)
	require.False(t, chat.Unread)
}

// A first login lists hundreds of chats: an encrypted one must cost no request
// then, and one when it appears later.
func TestANewEncryptedChatAsksForHistoryOnlyAfterTheChatsAreListed(t *testing.T) {
	_, first, _ := loggedIn(t)
	first.DeliverEmptyChat("c1", table.ENCRYPTED_OVER_WA_ONE_TO_ONE)
	_, later := listed(t)
	later.DeliverEmptyChat("c1", table.ENCRYPTED_OVER_WA_ONE_TO_ONE)
	require.Eventually(t, func() bool { return later.FetchCount("c1") == 1 }, 5*time.Second, 10*time.Millisecond)
	require.Zero(t, first.FetchCount("c1"))
}
