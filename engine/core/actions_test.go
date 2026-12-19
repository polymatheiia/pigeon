package core

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/event"

	"unifiedmessenger/engine/fakenet"
	"unifiedmessenger/engine/store"
)

// withMessage is a logged-in engine with one chat where bob said "hi" (network ID m1).
func withMessage(t *testing.T) (*Engine, *fakenet.Network, string, store.Message, string) {
	t.Helper()
	e, net, dir := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	chatID := onlyChat(t, e).ID
	return e, net, chatID, messages(t, e, chatID)[0], dir
}

// byID finds a message in a chat.
func byID(t *testing.T, e *Engine, chatID, id string) store.Message {
	t.Helper()
	for _, m := range messages(t, e, chatID) {
		if m.ID == id {
			return m
		}
	}
	t.Fatalf("message %s is not stored", id)
	return store.Message{}
}

func eventually(t *testing.T, condition func() bool) {
	t.Helper()
	require.Eventually(t, condition, 5*time.Second, 5*time.Millisecond)
}

func TestReactReachesTheNetworkAndShows(t *testing.T) {
	e, net, chatID, m, _ := withMessage(t)
	require.NoError(t, e.React(ctx, m.ID, "👍"))
	require.Equal(t, []fakenet.Action{{Kind: "react", Chat: "c1", Target: "m1", Text: "👍"}}, net.Actions())
	got := byID(t, e, chatID, m.ID)
	require.Equal(t, []store.MessageReaction{{Emoji: "👍", Count: 1, Mine: true}}, got.Reactions)
}

func TestAnotherReactionReplacesTheOwn(t *testing.T) {
	e, _, chatID, m, _ := withMessage(t)
	require.NoError(t, e.React(ctx, m.ID, "👍"))
	require.NoError(t, e.React(ctx, m.ID, "❤️"))
	got := byID(t, e, chatID, m.ID).Reactions
	require.Len(t, got, 1, "the network takes one reaction per person")
	require.Equal(t, "❤️", got[0].Emoji)
}

func TestUnreactTakesTheReactionBack(t *testing.T) {
	e, net, chatID, m, _ := withMessage(t)
	require.NoError(t, e.React(ctx, m.ID, "👍"))
	require.NoError(t, e.Unreact(ctx, m.ID, "👍"))
	require.Equal(t, fakenet.Action{Kind: "unreact", Chat: "c1", Target: "m1", Text: "👍"}, net.Actions()[1])
	require.Empty(t, byID(t, e, chatID, m.ID).Reactions)
	require.Error(t, e.Unreact(ctx, m.ID, "👍"), "there is no such reaction left")
}

func TestAFailedReactionLeavesTheMessageAsItWas(t *testing.T) {
	e, net, chatID, m, _ := withMessage(t)
	net.FailActions(errors.New("reaction refused"))
	err := e.React(ctx, m.ID, "👍")
	require.ErrorContains(t, err, "reaction refused")
	require.Empty(t, byID(t, e, chatID, m.ID).Reactions)
	require.Empty(t, net.Actions())
}

func TestAFailedUnreactKeepsTheReaction(t *testing.T) {
	e, net, chatID, m, _ := withMessage(t)
	require.NoError(t, e.React(ctx, m.ID, "👍"))
	net.FailActions(errors.New("nope"))
	require.Error(t, e.Unreact(ctx, m.ID, "👍"))
	require.Len(t, byID(t, e, chatID, m.ID).Reactions, 1)
}

func TestReplyQuotesTheOriginalOnTheNetwork(t *testing.T) {
	e, net, chatID, m, _ := withMessage(t)
	id, err := e.Reply(ctx, m.ID, "yes")
	require.NoError(t, err)
	require.Equal(t, []fakenet.Action{{Kind: "reply", Chat: "c1", Target: "m1", Text: "yes"}}, net.Actions())
	got := byID(t, e, chatID, id)
	require.Equal(t, "sent", got.Status)
	require.Equal(t, &store.Quote{MessageID: m.ID, SenderName: "bob", Body: "hi"}, got.ReplyTo)
}

func TestARetriedReplyStillQuotes(t *testing.T) {
	e, net, chatID, m, _ := withMessage(t)
	net.FailSends(true)
	id, err := e.Reply(ctx, m.ID, "yes")
	require.NoError(t, err)
	eventually(t, func() bool { return byID(t, e, chatID, id).Status == "failed" })
	net.FailSends(false)
	again, err := e.Retry(ctx, id)
	require.NoError(t, err)
	eventually(t, func() bool { return byID(t, e, chatID, again).Status == "sent" })
	require.Equal(t, "m1", net.Actions()[0].Target)
	require.Equal(t, m.ID, byID(t, e, chatID, again).ReplyTo.MessageID)
}

func TestReplyToAnUnsentMessageIsRefused(t *testing.T) {
	e, net, _, m, _ := withMessage(t)
	net.DeliverUnsend("c1", "m1", "bob")
	eventually(t, func() bool { _, err := e.Reply(ctx, m.ID, "x"); return errors.Is(err, ErrNotAllowed) })
	require.Empty(t, net.Actions())
}

func TestEditChangesTheTextOnTheNetworkAndHere(t *testing.T) {
	e, net, chatID, _, _ := withMessage(t)
	sent := sendText(t, e, chatID, "teh")
	require.NoError(t, e.Edit(ctx, sent, "the"))
	require.Equal(t, fakenet.Action{Kind: "edit", Chat: "c1", Target: net.SentIDs()[0], Text: "the"}, net.Actions()[0])
	got := byID(t, e, chatID, sent)
	require.Equal(t, "the", got.Body)
	require.True(t, got.Edited)
	require.Equal(t, "the", onlyChat(t, e).Preview)
}

func TestAnEditIsStoredWithItsMarkOrNotAtAll(t *testing.T) {
	e, _, chatID, _, _ := withMessage(t)
	sent := sendText(t, e, chatID, "teh")
	_, err := e.st.DB().Exec(ctx, "CREATE TRIGGER no_mark BEFORE UPDATE OF edited ON um_message WHEN NEW.edited AND NOT OLD.edited BEGIN SELECT RAISE(ABORT, 'no'); END")
	require.NoError(t, err)
	require.Error(t, e.Edit(ctx, sent, "the"))
	got := byID(t, e, chatID, sent)
	require.Equal(t, "teh", got.Body, "the text changed although the edit failed")
	require.False(t, got.Edited)
}

func TestAFailedEditKeepsTheOldText(t *testing.T) {
	e, net, chatID, _, _ := withMessage(t)
	sent := sendText(t, e, chatID, "teh")
	net.FailActions(errors.New("too late"))
	require.ErrorContains(t, e.Edit(ctx, sent, "the"), "too late")
	got := byID(t, e, chatID, sent)
	require.Equal(t, "teh", got.Body)
	require.False(t, got.Edited)
}

func TestEditIsRefusedWhereTheNetworkDoesNotAllowIt(t *testing.T) {
	e, net, chatID, m, _ := withMessage(t)
	require.ErrorIs(t, e.Edit(ctx, m.ID, "x"), ErrNotAllowed, "someone else's message")
	sent := sendText(t, e, chatID, "mine")
	require.ErrorIs(t, e.Edit(ctx, sent, "   "), ErrEmptyText)
	for i := range 5 {
		require.NoError(t, e.Edit(ctx, sent, "v"+string(rune('a'+i))))
	}
	require.ErrorIs(t, e.Edit(ctx, sent, "sixth"), ErrNotAllowed, "five edits at most")
	require.Len(t, net.Actions(), 5)
	require.Equal(t, "ve", byID(t, e, chatID, sent).Body)
}

func TestEditIsRefusedAfterTheTimeLimit(t *testing.T) {
	e, net, chatID, _, _ := withMessage(t)
	sent := sendText(t, e, chatID, "old")
	_, err := e.st.UpsertMessage(ctx, store.Message{ID: sent, ChatID: chatID, SenderID: string(owner), Body: "old",
		TimestampMS: time.Now().Add(-16 * time.Minute).UnixMilli(), FromMe: true})
	require.NoError(t, err)
	require.ErrorIs(t, e.Edit(ctx, sent, "new"), ErrNotAllowed)
	require.Empty(t, net.Actions())
}

func TestUnsendTakesTheMessageBackAndLeavesALine(t *testing.T) {
	e, net, chatID, _, _ := withMessage(t)
	sent := sendText(t, e, chatID, "SECRET-WORDS")
	require.NoError(t, e.Unsend(ctx, sent))
	require.Equal(t, fakenet.Action{Kind: "unsend", Chat: "c1", Target: net.SentIDs()[0]}, net.Actions()[0])
	got := byID(t, e, chatID, sent)
	require.True(t, got.Unsent)
	require.Empty(t, got.Body)
	require.Equal(t, "hi", onlyChat(t, e).Preview)
	require.ErrorIs(t, e.Edit(ctx, sent, "x"), ErrNotAllowed)
	require.ErrorIs(t, e.React(ctx, sent, "👍"), ErrNotAllowed)
}

func TestAFailedUnsendKeepsTheMessage(t *testing.T) {
	e, net, chatID, _, _ := withMessage(t)
	sent := sendText(t, e, chatID, "stays")
	net.FailActions(errors.New("refused"))
	require.ErrorContains(t, e.Unsend(ctx, sent), "refused")
	got := byID(t, e, chatID, sent)
	require.False(t, got.Unsent)
	require.Equal(t, "stays", got.Body)
}

func TestSomeoneElsesMessageCannotBeUnsent(t *testing.T) {
	e, net, _, m, _ := withMessage(t)
	require.ErrorIs(t, e.Unsend(ctx, m.ID), ErrNotAllowed)
	require.Empty(t, net.Actions())
}

func TestActionsNeedAKnownMessageAndAChatThatIsNotARequest(t *testing.T) {
	e, net, _, _, _ := withMessage(t)
	require.ErrorIs(t, e.React(ctx, "$nope", "👍"), ErrUnknownMessage)
	require.ErrorIs(t, e.Edit(ctx, "$nope", "x"), ErrUnknownMessage)
	require.ErrorIs(t, e.Unsend(ctx, "$nope"), ErrUnknownMessage)
	_, err := e.Reply(ctx, "$nope", "x")
	require.ErrorIs(t, err, ErrUnknownMessage)

	net.AddChat("r1", fakenet.ChatSpec{Direct: true, Request: true})
	net.Deliver("r1", "q1", "eve", "hello")
	var request store.Chat
	eventually(t, func() bool {
		chats, _ := e.Chats(ctx)
		for _, c := range chats {
			if c.Request {
				request = c
			}
		}
		return request.ID != ""
	})
	eventually(t, func() bool { return len(messages(t, e, request.ID)) == 1 })
	require.ErrorIs(t, e.React(ctx, messages(t, e, request.ID)[0].ID, "👍"), ErrRequest)
	require.Empty(t, net.Actions())
}

func TestWhatIsAllowedIsReportedWithTheMessages(t *testing.T) {
	e, net, chatID, m, _ := withMessage(t)
	sent := sendText(t, e, chatID, "mine")
	allowed := func(id string) *store.Allowed { return byID(t, e, chatID, id).Actions }
	require.Equal(t, &store.Allowed{React: true, Reply: true}, allowed(m.ID))
	require.Equal(t, &store.Allowed{React: true, Reply: true, Edit: true, Unsend: true}, allowed(sent))

	net.FailSends(true)
	failed, err := e.Send(ctx, chatID, "x")
	require.NoError(t, err)
	eventually(t, func() bool { return byID(t, e, chatID, failed).Status == "failed" })
	require.Equal(t, &store.Allowed{}, allowed(failed), "a message that did not go has no actions")

	require.NoError(t, e.Unsend(ctx, sent))
	require.Equal(t, &store.Allowed{}, allowed(sent))
}

func TestAMessageWithAFileCannotBeEdited(t *testing.T) {
	e, _, chatID, _, _ := withMessage(t)
	sent := sendText(t, e, chatID, "caption")
	_, err := e.st.UpsertMessage(ctx, store.Message{ID: sent, ChatID: chatID, SenderID: string(owner), Body: "caption",
		TimestampMS: time.Now().UnixMilli(), FromMe: true, Media: &store.Media{Kind: "photo", Name: "a.jpg", MIME: "image/jpeg", Size: 1}})
	require.NoError(t, err)
	got := byID(t, e, chatID, sent).Actions
	require.False(t, got.Edit)
	require.True(t, got.Unsend)
	require.ErrorIs(t, e.Edit(ctx, sent, "x"), ErrNotAllowed)
}

func TestWhatOthersDoIsFollowed(t *testing.T) {
	e, net, chatID, m, dir := withMessage(t)
	sent := sendText(t, e, chatID, "see you at six?")

	net.DeliverReaction("c1", net.SentIDs()[0], "bob", "❤️")
	eventually(t, func() bool { return len(byID(t, e, chatID, sent).Reactions) == 1 })
	require.Equal(t, "see you at six?", onlyChat(t, e).Preview, "a reaction does not move the chat")

	net.DeliverReply("c1", "m2", "bob", "yes, at the station", net.SentIDs()[0])
	eventually(t, func() bool { return len(messages(t, e, chatID)) == 3 })
	reply := messages(t, e, chatID)[2]
	annotated, err := e.st.Annotate(ctx, []store.Message{reply})
	require.NoError(t, err)
	require.Equal(t, "see you at six?", annotated[0].ReplyTo.Body)

	net.DeliverEdit("c1", "m1", "bob", "NEW-WORDS")
	eventually(t, func() bool { return byID(t, e, chatID, m.ID).Edited })
	require.Equal(t, "NEW-WORDS", byID(t, e, chatID, m.ID).Body)

	net.RemoveReaction("c1", net.SentIDs()[0], "bob", "❤️")
	eventually(t, func() bool { return len(byID(t, e, chatID, sent).Reactions) == 0 })

	net.DeliverUnsend("c1", "m1", "bob")
	eventually(t, func() bool { return byID(t, e, chatID, m.ID).Unsent })
	require.Empty(t, byID(t, e, chatID, m.ID).Body)

	e.Close()
	logged, err := os.ReadFile(filepath.Join(dir, "engine.log"))
	require.NoError(t, err)
	require.NotContains(t, string(logged), "NEW-WORDS")
}

func TestReplacedAndUnsentTextIsNotKeptAnywhere(t *testing.T) {
	e, net, chatID, m, dir := withMessage(t)
	net.DeliverEdit("c1", "m1", "bob", "second version")
	eventually(t, func() bool { return byID(t, e, chatID, m.ID).Edited })
	sent := sendText(t, e, chatID, "FIRST-VERSION")
	require.NoError(t, e.Edit(ctx, sent, "REPLACEMENT"))
	require.NoError(t, e.Unsend(ctx, sent))
	net.DeliverUnsend("c1", "m1", "bob")
	eventually(t, func() bool { return byID(t, e, chatID, m.ID).Unsent })

	for _, text := range []string{"hi", "second version", "FIRST-VERSION", "REPLACEMENT"} {
		require.NotContains(t, dumpText(t, e), text)
	}
	e.Close()
	logged, err := os.ReadFile(filepath.Join(dir, "engine.log"))
	require.NoError(t, err)
	for _, text := range []string{"second version", "FIRST-VERSION", "REPLACEMENT"} {
		require.NotContains(t, string(logged), text)
	}
}

func dumpText(t *testing.T, e *Engine) string {
	t.Helper()
	var all string
	for _, q := range []string{
		"SELECT COALESCE(group_concat(body), '') FROM um_message",
		"SELECT COALESCE(group_concat(preview), '') FROM um_chat",
		"SELECT COALESCE(group_concat(emoji), '') FROM um_reaction",
	} {
		var part string
		require.NoError(t, e.db.QueryRow(ctx, q).Scan(&part))
		all += part
	}
	return all
}

func sendText(t *testing.T, e *Engine, chatID, text string) string {
	t.Helper()
	id, err := e.Send(ctx, chatID, text)
	require.NoError(t, err)
	eventually(t, func() bool { return byID(t, e, chatID, id).Status == "sent" })
	return id
}

func TestUnsendLineFollowsTheProfile(t *testing.T) {
	for _, test := range []struct {
		name    string
		profile *Profile
		line    bool
	}{{"messenger leaves a line", nil, true}, {"instagram leaves none", &Profile{RemoveUnsent: true}, false}} {
		t.Run(test.name, func(t *testing.T) {
			dir, net := t.TempDir(), fakenet.New()
			e, err := Open(ctx, Config{DataDir: dir, Key: make([]byte, 32), Network: net, ConnectWindow: time.Millisecond, Profile: test.profile})
			require.NoError(t, err)
			t.Cleanup(e.Close)
			<-e.Started()
			require.NoError(t, net.AddLogin(ctx))
			net.Deliver("c1", "m1", "bob", "SECRET")
			chatID := onlyChat(t, e).ID
			net.DeliverReply("c1", "m2", "bob", "re", "m1")
			eventually(t, func() bool { return len(messages(t, e, chatID)) == 2 })
			net.DeliverUnsend("c1", "m1", "bob")
			want := 1
			if test.line {
				want = 2
			}
			eventually(t, func() bool { return len(messages(t, e, chatID)) == want })
			all, err := e.st.Annotate(ctx, messages(t, e, chatID))
			require.NoError(t, err)
			require.Equal(t, test.line, all[0].Unsent)
			require.True(t, all[len(all)-1].ReplyTo.Unsent, "a quote of an unsent message says so")
		})
	}
}

func TestOnlyTheReactionsAChatTakesAreAllowed(t *testing.T) {
	dir, net := t.TempDir(), fakenet.New()
	net.SetVariant(fakenet.Variant{Capabilities: func(_ context.Context, _ *bridgev2.Portal) *event.RoomFeatures {
		return &event.RoomFeatures{Reaction: event.CapLevelFullySupported, ReactionCount: 1, AllowedReactions: []string{"👍", "❤️"}}
	}})
	e := open(t, dir, net, nil)
	require.NoError(t, net.AddLogin(ctx))
	net.Deliver("c1", "m1", "bob", "hi")
	chatID := onlyChat(t, e).ID
	m := messages(t, e, chatID)[0]
	require.Equal(t, &store.Allowed{React: true, Emoji: []string{"👍", "❤️"}}, m.Actions)
	require.ErrorIs(t, e.React(ctx, m.ID, "😂"), ErrNotAllowed)
	require.Empty(t, net.Actions())
	require.NoError(t, e.React(ctx, m.ID, "👍"))
}

func TestAnAnswerThatNeverComesIsNotSure(t *testing.T) {
	e, net, chatID, _, _ := withMessage(t)
	sent := sendText(t, e, chatID, "x")
	net.FailActions(context.DeadlineExceeded)
	err := e.Edit(ctx, sent, "y")
	require.Error(t, err)
	require.Equal(t, "x", byID(t, e, chatID, sent).Body)
}

func TestTheTimeLimitOfAnEditFollowsTheEnginesClock(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	net.Deliver("c1", "m1", "bob", "hi")
	chatID := onlyChat(t, e).ID
	sent := sendText(t, e, chatID, "old")
	// The message is stamped with the real time; the engine's clock is a moment later, then 16 minutes later.
	c.Advance(time.Since(c.Now()) + time.Minute)
	require.True(t, byID(t, e, chatID, sent).Actions.Edit)
	c.Advance(16 * time.Minute)
	require.False(t, byID(t, e, chatID, sent).Actions.Edit)
}

// A reply is stored whole or not at all: a failed second step leaves no pending message that was never queued.
func TestReplyThatFailsToStoreTheLinkLeavesNoMessage(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	chat := onlyChat(t, e).ID
	_, err := e.db.Exec(ctx, "CREATE TRIGGER no_reply BEFORE UPDATE OF reply_to ON um_message BEGIN SELECT RAISE(ABORT, 'disk is busy'); END")
	require.NoError(t, err)
	_, err = e.Reply(ctx, messages(t, e, chat)[0].ID, "answer")
	require.ErrorContains(t, err, "disk is busy")
	require.Len(t, messages(t, e, chat), 1, "no half-stored reply")
	require.Empty(t, net.Sent())
}

// Reactions, edits and takings back go to the network too: a loop in the app cannot send them without end.
func TestActionsAreCappedPerMinute(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	m := messages(t, e, chatID)[0]
	for i := range actionsPerMinute {
		require.NoError(t, e.React(ctx, m.ID, []string{"👍", "❤️"}[i%2]), "action %d", i)
	}
	err := e.React(ctx, m.ID, "👍")
	require.ErrorIs(t, err, ErrSendRate)
	require.Len(t, net.Actions(), actionsPerMinute)
	c.Advance(time.Minute + time.Second)
	require.NoError(t, e.React(ctx, m.ID, "👍"))
}
