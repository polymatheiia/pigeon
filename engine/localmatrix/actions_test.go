package localmatrix

import (
	"context"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"maunium.net/go/mautrix"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"

	"unifiedmessenger/engine/store"
)

func reactionContent(target id.EventID, emoji string) *event.Content {
	return &event.Content{Parsed: &event.ReactionEventContent{
		RelatesTo: event.RelatesTo{Type: event.RelAnnotation, EventID: target, Key: emoji},
	}}
}

func (f *fixture) react(t *testing.T, intent bridgev2.MatrixAPI, roomID id.RoomID, target id.EventID, emoji string) id.EventID {
	t.Helper()
	resp, err := intent.SendMessage(context.Background(), roomID, event.EventReaction, reactionContent(target, emoji), nil)
	require.NoError(t, err)
	return resp.EventID
}

func (f *fixture) redact(t *testing.T, intent bridgev2.MatrixAPI, roomID id.RoomID, target id.EventID, extra *bridgev2.MatrixSendExtra) {
	t.Helper()
	_, err := intent.SendMessage(context.Background(), roomID, event.EventRedaction,
		&event.Content{Parsed: &event.RedactionEventContent{Redacts: target}}, extra)
	require.NoError(t, err)
}

func (f *fixture) annotated(t *testing.T, roomID id.RoomID) []store.Message {
	t.Helper()
	got, err := f.st.Annotate(context.Background(), f.messages(t, roomID))
	require.NoError(t, err)
	return got
}

func (f *fixture) reactionEvents() (events []Event) {
	for _, e := range f.events {
		if e.Type == "reaction" {
			events = append(events, e)
		}
	}
	return
}

func TestReactionIsStoredAndNotifiesOnTheOwnersMessage(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	mine := send(t, f.ownIntent(t), roomID, textContent("see you at six"), nil)
	f.react(t, f.c.GhostIntent("42"), roomID, mine, "❤️")

	got := f.annotated(t, roomID)[0]
	require.Len(t, got.Reactions, 1)
	require.Equal(t, "❤️", got.Reactions[0].Emoji)
	require.False(t, got.Reactions[0].Mine)
	events := f.reactionEvents()
	require.Len(t, events, 1)
	require.True(t, events[0].Notify)
	require.Equal(t, "❤️", events[0].Emoji)
	require.Equal(t, string(mine), events[0].MessageID)
	require.Equal(t, string(roomID), events[0].ChatID)
}

func TestReactionToSomeoneElsesMessageDoesNotNotify(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	theirs := send(t, f.c.GhostIntent("42"), roomID, textContent("hi"), nil)
	f.react(t, f.c.GhostIntent("43"), roomID, theirs, "👍")
	require.Len(t, f.annotated(t, roomID)[0].Reactions, 1)
	require.False(t, f.reactionEvents()[0].Notify)
}

func TestOwnReactionFromAnotherDeviceIsMineAndSilent(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	theirs := send(t, f.c.GhostIntent("42"), roomID, textContent("hi"), nil)
	f.react(t, f.ownIntent(t), roomID, theirs, "👍")
	got := f.annotated(t, roomID)[0]
	require.True(t, got.Reactions[0].Mine)
	require.False(t, f.reactionEvents()[0].Notify)
}

func TestReactionDoesNotMarkUnreadOrMoveTheChat(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	mine := send(t, f.ownIntent(t), roomID, textContent("hi"), &bridgev2.MatrixSendExtra{Timestamp: time.UnixMilli(1000)})
	before := f.chat(t, roomID)
	f.react(t, f.c.GhostIntent("42"), roomID, mine, "❤️")
	after := f.chat(t, roomID)
	require.False(t, after.Unread)
	require.Equal(t, before.LastActivityMS, after.LastActivityMS)
	require.Equal(t, before.Preview, after.Preview)
}

func TestReactionToAnUnknownMessageIsDropped(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	f.react(t, f.c.GhostIntent("42"), roomID, "$nothing", "❤️")
	require.Empty(t, f.reactionEvents())
}

func TestRemovingAReactionRemovesOnlyTheReaction(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	mine := send(t, f.ownIntent(t), roomID, textContent("hi"), nil)
	reaction := f.react(t, f.c.GhostIntent("42"), roomID, mine, "❤️")
	f.redact(t, f.c.GhostIntent("42"), roomID, reaction, nil)
	got := f.annotated(t, roomID)
	require.Len(t, got, 1)
	require.Empty(t, got[0].Reactions)
	last := f.events[len(f.events)-1]
	require.Equal(t, "reaction", last.Type)
	require.False(t, last.Notify, "removing a reaction does not notify")
}

func TestHistoryReactionsDoNotNotifyButCaughtUpOnesDo(t *testing.T) {
	for _, test := range []struct {
		name          string
		live, forward bool
	}{{"history", false, false}, {"caught up after a reconnect", true, true}} {
		t.Run(test.name, func(t *testing.T) {
			f := setup(t)
			roomID := f.room(t)
			mine := send(t, f.ownIntent(t), roomID, textContent("hi"), nil)
			batch := &mautrix.ReqBeeperBatchSend{Forward: test.forward, SendNotification: test.live, Events: []*event.Event{{
				ID: "$r1", Sender: f.c.GhostIntent("42").GetMXID(), Type: event.EventReaction, Timestamp: 5,
				Content: *reactionContent(mine, "❤️"),
			}}}
			f.batchSend(t, roomID, batch)
			f.batchSend(t, roomID, batch)
			require.Len(t, f.annotated(t, roomID)[0].Reactions, 1)
			notifies := 0
			for _, e := range f.reactionEvents() {
				if e.Notify {
					notifies++
				}
			}
			if test.live {
				require.Equal(t, 1, notifies, "once, not again on redelivery")
			} else {
				require.Zero(t, notifies)
			}
		})
	}
}

func TestReplyRelationIsStored(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	// Stamped apart: two messages of one millisecond come in the order of their random IDs.
	first := send(t, f.c.GhostIntent("42"), roomID, textContent("see you at six?"), &bridgev2.MatrixSendExtra{Timestamp: time.UnixMilli(1000)})
	reply := &event.MessageEventContent{MsgType: event.MsgText, Body: "yes"}
	reply.RelatesTo = (&event.RelatesTo{}).SetReplyTo(first)
	second := send(t, f.ownIntent(t), roomID, &event.Content{Parsed: reply}, &bridgev2.MatrixSendExtra{Timestamp: time.UnixMilli(2000)})
	got := f.annotated(t, roomID)
	require.Equal(t, string(second), got[1].ID)
	require.Equal(t, string(first), got[1].ReplyTo.MessageID)
	require.Equal(t, "see you at six?", got[1].ReplyTo.Body)
	require.Nil(t, got[0].ReplyTo)
}

func TestAnEditMarksTheMessageEditedAndKeepsNoOldText(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	ghost := f.c.GhostIntent("42")
	first := send(t, ghost, roomID, textContent("OLD-TEXT"), nil)
	edit := &event.MessageEventContent{MsgType: event.MsgText, Body: "new"}
	edit.SetEdit(first)
	send(t, ghost, roomID, &event.Content{Parsed: edit}, nil)
	got := f.annotated(t, roomID)
	require.True(t, got[0].Edited)
	require.Equal(t, "new", got[0].Body)
	require.Equal(t, "new", f.chat(t, roomID).Preview)
}

func TestAMessageDecryptedLateIsNotMarkedEdited(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	first := send(t, f.c.GhostIntent("42"), roomID, textContent("notice"), partExtra(""))
	f.edit(t, first, "", f.photoPart(t))
	require.False(t, f.annotated(t, roomID)[0].Edited)
}

func TestAnUnsendLeavesALineWhereTheNetworkDoes(t *testing.T) {
	f := setup(t)
	f.c.UnsendLine = true
	roomID := f.room(t)
	ghost := f.c.GhostIntent("42")
	first := send(t, ghost, roomID, textContent("SECRET"), nil)
	f.react(t, f.ownIntent(t), roomID, first, "👍")
	f.redact(t, ghost, roomID, first, nil)
	got := f.annotated(t, roomID)
	require.Len(t, got, 1)
	require.True(t, got[0].Unsent)
	require.Empty(t, got[0].Body)
	require.Empty(t, got[0].Reactions)
	require.Empty(t, f.chat(t, roomID).Preview)
}

func TestAnUnsendRemovesTheMessageWhereTheNetworkLeavesNoLine(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	ghost := f.c.GhostIntent("42")
	first := send(t, ghost, roomID, textContent("SECRET"), nil)
	reply := &event.MessageEventContent{MsgType: event.MsgText, Body: "yes"}
	reply.RelatesTo = (&event.RelatesTo{}).SetReplyTo(first)
	send(t, f.ownIntent(t), roomID, &event.Content{Parsed: reply}, nil)
	f.redact(t, ghost, roomID, first, nil)
	got := f.annotated(t, roomID)
	require.Len(t, got, 1)
	require.True(t, got[0].ReplyTo.Unsent)
	require.Empty(t, got[0].ReplyTo.Body)
}

func TestAnUnsendRemovesTheCachedFile(t *testing.T) {
	f := setup(t)
	f.c.UnsendLine = true
	roomID := f.room(t)
	first := send(t, f.c.GhostIntent("42"), roomID, &event.Content{Parsed: f.photoPart(t)}, partExtra(""))
	_, err := f.st.SetMediaPath(context.Background(), string(first), "/cache/x", 1, 1)
	require.NoError(t, err)
	f.redact(t, f.c.GhostIntent("42"), roomID, first, nil)
	require.Nil(t, f.annotated(t, roomID)[0].Media)
}

func TestAMessageThatRanOutIsRemovedWithNoLineEvenWhereUnsendsLeaveOne(t *testing.T) {
	f := setup(t)
	f.c.UnsendLine = true
	roomID := f.room(t)
	first := send(t, f.c.GhostIntent("42"), roomID, textContent("fleeting"), nil)
	_, err := f.c.BotIntent().SendMessage(context.Background(), roomID, event.EventRedaction,
		&event.Content{Parsed: &event.RedactionEventContent{Redacts: first, Reason: "Message disappeared"}}, nil)
	require.NoError(t, err)
	require.Empty(t, f.messages(t, roomID))
}
