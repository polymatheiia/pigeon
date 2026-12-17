package mobile

import (
	"errors"
	"strings"
	"testing"
	"time"

	"github.com/stretchr/testify/require"

	"unifiedmessenger/engine/fakenet"
)

func TestMessagesCarryWhatIsAllowedAndWhatOthersDid(t *testing.T) {
	s, net, _, chatID := loggedInWithChat(t)
	got := messages(t, s, chatID)[0]
	require.Equal(t, object{"react": true, "reply": true, "edit": false, "unsend": false}, got["actions"])
	require.NotContains(t, got, "reactions", "nothing yet")

	net.DeliverReaction("c1", "m1", "bob", "❤️")
	require.Eventually(t, func() bool { return messages(t, s, chatID)[0]["reactions"] != nil }, 5*time.Second, 10*time.Millisecond)
	reaction := messages(t, s, chatID)[0]["reactions"].([]any)[0].(object)
	require.Equal(t, "❤️", reaction["emoji"])
	require.EqualValues(t, 1, reaction["count"])
	require.Equal(t, false, reaction["mine"])
}

func TestActionsGoThroughTheSession(t *testing.T) {
	s, net, _, chatID := loggedInWithChat(t)
	first := messages(t, s, chatID)[0]["id"].(string)
	require.NoError(t, s.React(first, "👍"))
	require.Equal(t, "react", net.Actions()[0].Kind)
	require.NoError(t, s.Unreact(first, "👍"))

	replyID, err := s.Reply(first, "yes")
	require.NoError(t, err)
	require.Eventually(t, func() bool {
		for _, m := range messages(t, s, chatID) {
			if m["id"] == replyID {
				return m["status"] == "sent"
			}
		}
		return false
	}, 5*time.Second, 10*time.Millisecond)
	var reply object
	for _, m := range messages(t, s, chatID) {
		if m["id"] == replyID {
			reply = m
		}
	}
	require.Equal(t, object{"messageID": first, "senderName": "bob", "body": "hello"}, reply["replyTo"])

	require.NoError(t, s.Edit(replyID, "yes!"))
	require.NoError(t, s.Unsend(replyID))
	require.Equal(t, []string{"react", "unreact", "reply", "edit", "unsend"}, kinds(net.Actions()))
}

func TestAFailedActionReturnsTheReason(t *testing.T) {
	s, net, _, chatID := loggedInWithChat(t)
	first := messages(t, s, chatID)[0]["id"].(string)
	net.FailActions(errors.New("not today"))
	require.ErrorContains(t, s.React(first, "👍"), "not today")
	require.NotContains(t, messages(t, s, chatID)[0], "reactions")
}

func TestAReactionToTheOwnersMessageSendsAnEventWithTheEmoji(t *testing.T) {
	s, net, events, chatID := loggedInWithChat(t)
	sent, err := s.Send(chatID, "see you")
	require.NoError(t, err)
	require.NotEmpty(t, sent)
	require.Eventually(t, func() bool { return len(net.SentIDs()) == 1 }, 5*time.Second, 10*time.Millisecond)
	net.DeliverReaction("c1", net.SentIDs()[0], "bob", "❤️")
	require.Eventually(t, func() bool {
		for _, p := range events.all() {
			if contains(p, `"type":"reaction"`) && contains(p, `"emoji":"❤️"`) && contains(p, `"notify":true`) {
				return true
			}
		}
		return false
	}, 5*time.Second, 10*time.Millisecond)
}

func contains(s, sub string) bool { return strings.Contains(s, sub) }

func kinds(actions []fakenet.Action) (out []string) {
	for _, a := range actions {
		out = append(out, a.Kind)
	}
	return
}
