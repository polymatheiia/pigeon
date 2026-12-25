package core

import (
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/connector"

	"pigeon/engine/fakenet"
	"pigeon/engine/localmatrix"
	"pigeon/engine/store"
)

// withBob is an account with one read chat, in which Bob wrote an hour ago.
func withBob(t *testing.T) (*Engine, *fakenet.Network, *sink, string) {
	t.Helper()
	net, s := fakenet.New(), &sink{}
	e := open(t, t.TempDir(), net, s)
	require.NoError(t, net.AddLogin(ctx))
	net.ListChat("Bob", connector.ThreadReadState{})
	net.Deliver("Bob", "m1", "bob", "hi")
	chatID := onlyChat(t, e).ID
	require.NoError(t, e.MarkRead(ctx, chatID))
	return e, net, s, chatID
}

func TestAChangedKeyIsALineInTheChat(t *testing.T) {
	e, net, s, chatID := withBob(t)
	before := onlyChat(t, e)
	at := time.Now().Add(time.Minute)
	net.ChangeKey("Bob", false, at)

	list := messages(t, e, chatID)
	require.Len(t, list, 2)
	line := list[1]
	require.Equal(t, store.NoticeKeyChanged, line.Notice)
	require.Equal(t, "The encryption key of Bob changed. This happens when they install the app again or change phones.", line.Body)
	require.Equal(t, at.UnixMilli(), line.TimestampMS)
	require.False(t, line.FromMe)
	require.Equal(t, before, onlyChat(t, e), "the chat list stays as it was")

	var told []localmatrix.Event
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, evt := range s.events {
		if evt.MessageID == line.ID {
			told = append(told, evt)
		}
	}
	require.Equal(t, []localmatrix.Event{{Type: "message", ChatID: chatID, MessageID: line.ID}}, told, "an open thread shows it, and nothing notifies")
}

func TestNothingCanBeDoneWithTheLineOfAChangedKey(t *testing.T) {
	e, net, _, chatID := withBob(t)
	net.ChangeKey("Bob", false, time.Now().Add(time.Minute))
	list := messages(t, e, chatID)
	require.True(t, list[0].Actions.React, "a message of Bob's can be reacted to")
	require.Equal(t, &store.Allowed{}, list[1].Actions)
	require.ErrorIs(t, e.React(ctx, list[1].ID, "👍"), ErrNotAllowed)
}

func TestAChangedKeyOfTheOwnersDeviceSaysSo(t *testing.T) {
	e, net, _, chatID := withBob(t)
	net.ChangeKey("Bob", true, time.Now().Add(time.Minute))
	require.Equal(t, "The encryption key of one of your own devices changed.", messages(t, e, chatID)[1].Body)
}

// Each device of a person can report the same change.
func TestOneChangeReportedTwiceIsOneLine(t *testing.T) {
	e, net, _, chatID := withBob(t)
	at := time.Now().Add(time.Minute)
	net.ChangeKey("Bob", false, at)
	net.ChangeKey("Bob", false, at.Add(time.Second))
	require.Len(t, messages(t, e, chatID), 2)
	net.ChangeKey("Bob", false, at.Add(2*time.Hour))
	require.Len(t, messages(t, e, chatID), 3, "a later change is another one")
}

func TestAChangedKeyMakesNoChat(t *testing.T) {
	e, net, _, _ := withBob(t)
	net.ChangeKey("Eve", false, time.Now())
	require.Equal(t, "Bob", onlyChat(t, e).Name)
}

// A second device may report the change only after a message has come in between.
func TestOneChangeReportedAgainAfterAMessageIsOneLine(t *testing.T) {
	e, net, _, chatID := withBob(t)
	at := time.Now().Add(time.Minute)
	net.ChangeKey("Bob", false, at)
	net.DeliverAt("Bob", "m2", "bob", "new phone", at.Add(time.Second), false)
	require.Eventually(t, func() bool { return len(messages(t, e, chatID)) == 3 }, 5*time.Second, 10*time.Millisecond)
	net.ChangeKey("Bob", false, at.Add(2*time.Second))
	require.Len(t, messages(t, e, chatID), 3)

	// The key of one of the owner's own devices is another change, with its own line.
	net.ChangeKey("Bob", true, at.Add(3*time.Second))
	require.Len(t, messages(t, e, chatID), 4)
}
