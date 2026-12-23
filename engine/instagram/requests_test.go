package instagram_test

import (
	"errors"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"

	"pigeon/engine/core"
	"pigeon/engine/fakenet"
	"pigeon/engine/localmatrix"
	"pigeon/engine/store"
)

var request = fakenet.ChatSpec{Direct: true, Request: true}

// requested is an account holding one message request.
func requested(t *testing.T) (*account, store.Chat) {
	t.Helper()
	a := newAccount(t)
	a.net.AddChat("r1", request)
	a.net.Deliver("r1", "m1", "eve", "hi")
	chat := a.onlyChat(t)
	require.True(t, chat.Request)
	return a, chat
}

func (a *account) onlyChat(t *testing.T) store.Chat {
	t.Helper()
	var chat store.Chat
	require.Eventually(t, func() bool {
		chats, err := a.e.Chats(ctx)
		if err != nil || len(chats) != 1 {
			return false
		}
		chat = chats[0]
		return true
	}, 5*time.Second, 10*time.Millisecond)
	return chat
}

// Instagram's pending and spam folders both come as a request.
func TestRequestIsInRequests(t *testing.T) {
	_, chat := requested(t)
	assert.True(t, chat.Request)
	assert.True(t, chat.Unread)
	assert.Equal(t, "instagram", chat.Network)
}

func TestAnOrdinaryChatIsNotARequest(t *testing.T) {
	a := newAccount(t)
	a.chat(t)
	assert.False(t, a.onlyChat(t).Request)
}

func TestAChatIsNotCalledEndToEndEncrypted(t *testing.T) {
	a := newAccount(t)
	a.chat(t)
	assert.False(t, a.onlyChat(t).Encrypted)
}

func TestRequestDoesNotNotify(t *testing.T) {
	a := newAccount(t)
	var seen []bool
	a.events.on = func(e localmatrix.Event) {
		if e.Type == "message" && e.Notify {
			chats, err := a.e.Chats(ctx)
			require.NoError(t, err)
			for _, c := range chats {
				seen = append(seen, c.Request)
			}
		}
	}
	a.net.AddChat("r1", request)
	a.net.Deliver("r1", "m1", "eve", "hi")
	a.onlyChat(t)
	require.Eventually(t, func() bool {
		return a.events.saw(func(e localmatrix.Event) bool { return e.Type == "message" && e.Notify })
	}, 5*time.Second, 10*time.Millisecond)
	// By the time the app hears of the message the chat is a request, which the
	// app does not notify for.
	require.NotEmpty(t, seen)
	for _, request := range seen {
		assert.True(t, request)
	}
}

func TestOpeningARequestSendsNoReceiptAndRefusesReplies(t *testing.T) {
	a, chat := requested(t)
	require.NoError(t, a.e.MarkRead(ctx, chat.ID))
	assert.Empty(t, a.net.ReadReceipts())
	assert.Empty(t, a.net.ImplicitReceipts())
	assert.False(t, a.onlyChat(t).Unread)

	_, err := a.e.Send(ctx, chat.ID, "who?")
	require.ErrorIs(t, err, core.ErrRequest)
	assert.Equal(t, 0, a.net.Attempts())
}

func TestAcceptReachesInstagramAndMovesToAll(t *testing.T) {
	a, chat := requested(t)
	require.NoError(t, a.e.AcceptRequest(ctx, chat.ID))
	assert.Equal(t, []string{"r1"}, a.net.Accepted())
	assert.False(t, a.onlyChat(t).Request)
	_, err := a.e.Send(ctx, chat.ID, "hello")
	require.NoError(t, err)
	require.Eventually(t, func() bool { return len(a.net.Sent()) == 1 }, 5*time.Second, 10*time.Millisecond)
}

func TestDeleteReachesInstagramAndForgetsTheChat(t *testing.T) {
	a, chat := requested(t)
	require.NoError(t, a.e.DeleteRequest(ctx, chat.ID))
	assert.Equal(t, []string{"r1"}, a.net.Deleted())
	chats, err := a.e.Chats(ctx)
	require.NoError(t, err)
	assert.Empty(t, chats)
}

// Neither may tell the sender that the request was read.
func TestAcceptingOrDeletingMarksNothingRead(t *testing.T) {
	for name, act := range map[string]func(*core.Engine, string) error{
		"accept": func(e *core.Engine, id string) error { return e.AcceptRequest(ctx, id) },
		"delete": func(e *core.Engine, id string) error { return e.DeleteRequest(ctx, id) },
	} {
		t.Run(name, func(t *testing.T) {
			a, chat := requested(t)
			require.NoError(t, act(a.e, chat.ID))
			assert.Empty(t, a.net.ImplicitReceipts())
			assert.Empty(t, a.net.ReadReceipts())
		})
	}
}

func TestDeleteOfAnOrdinaryChatIsRefused(t *testing.T) {
	a := newAccount(t)
	chat := a.chat(t)
	assert.ErrorIs(t, a.e.DeleteRequest(ctx, chat), core.ErrNotRequest)
	assert.Empty(t, a.net.Deleted())
}

func TestAFailedAcceptStaysARequest(t *testing.T) {
	a, chat := requested(t)
	a.net.FailRequests(errors.New("offline"))
	require.Error(t, a.e.AcceptRequest(ctx, chat.ID))
	assert.True(t, a.onlyChat(t).Request)
	halted, _ := a.e.Halted()
	assert.False(t, halted)
}

func TestACheckpointOnAcceptHalts(t *testing.T) {
	a, chat := requested(t)
	a.net.FailRequests(httpclient.ErrCheckpointRequired)
	require.Error(t, a.e.AcceptRequest(ctx, chat.ID))
	a.waitHalted(t, "checkpoint")
}

func TestRequestSurvivesRestart(t *testing.T) {
	a, _ := requested(t)
	a.e.Close()
	b := openAccount(t, a.dir, a.net)
	chat := b.onlyChat(t)
	assert.True(t, chat.Request)
	assert.ErrorIs(t, func() error { _, err := b.e.Send(ctx, chat.ID, "x"); return err }(), core.ErrRequest)
}

func TestAnAcceptedChatStaysAcceptedOnTheNextMessage(t *testing.T) {
	a, chat := requested(t)
	require.NoError(t, a.e.AcceptRequest(ctx, chat.ID))
	a.net.AddChat("r1", fakenet.ChatSpec{Direct: true})
	a.net.Deliver("r1", "m2", "eve", "again")
	require.Eventually(t, func() bool {
		ms, _ := a.e.Messages(ctx, chat.ID, 0, "")
		return len(ms) == 2
	}, 5*time.Second, 10*time.Millisecond)
	assert.False(t, a.onlyChat(t).Request)
}
