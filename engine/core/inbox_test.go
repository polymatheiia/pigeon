package core

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"
	"go.mau.fi/mautrix-meta/pkg/messagix/table"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/status"
	"maunium.net/go/mautrix/event"

	"pigeon/engine/fakenet"
	"pigeon/engine/localmatrix"
	"pigeon/engine/store"
)

// withRequest returns a logged-in engine holding one message request.
func withRequest(t *testing.T) (*Engine, *fakenet.Network, store.Chat) {
	t.Helper()
	e, net, _ := loggedIn(t)
	net.AddChat("r1", fakenet.ChatSpec{Direct: true, Request: true})
	net.Deliver("r1", "m1", "eve", "hi")
	chat := onlyChat(t, e)
	require.True(t, chat.Request)
	return e, net, chat
}

func TestARequestSendsNoReceiptAndRefusesReplies(t *testing.T) {
	e, net, chat := withRequest(t)
	require.True(t, chat.Unread)
	require.NoError(t, e.MarkRead(ctx, chat.ID))
	require.Empty(t, net.ReadReceipts())
	require.False(t, onlyChat(t, e).Unread)
	_, err := e.Send(ctx, chat.ID, "who?")
	require.ErrorIs(t, err, ErrRequest)
	require.Empty(t, net.Sent())
	require.Len(t, messages(t, e, chat.ID), 1)
}

func TestAcceptingARequestAllowsReplies(t *testing.T) {
	e, net, chat := withRequest(t)
	require.NoError(t, e.AcceptRequest(ctx, chat.ID))
	require.Equal(t, []string{"r1"}, net.Accepted())
	require.False(t, onlyChat(t, e).Request)
	_, err := e.Send(ctx, chat.ID, "hello")
	require.NoError(t, err)
	require.Equal(t, []string{"hello"}, net.Sent())
}

// Neither may tell the sender that the request was read.
func TestAcceptingOrDeletingARequestMarksNothingRead(t *testing.T) {
	for name, act := range map[string]func(*Engine, context.Context, string) error{
		"accept": (*Engine).AcceptRequest,
		"delete": (*Engine).DeleteRequest,
	} {
		t.Run(name, func(t *testing.T) {
			e, net, chat := withRequest(t)
			require.NoError(t, act(e, ctx, chat.ID))
			require.Empty(t, net.ImplicitReceipts())
			require.Empty(t, net.ReadReceipts())
		})
	}
}

func TestAFailedAcceptStaysARequest(t *testing.T) {
	e, net, chat := withRequest(t)
	net.FailRequests(errors.New("offline"))
	require.Error(t, e.AcceptRequest(ctx, chat.ID))
	require.True(t, onlyChat(t, e).Request)
	require.False(t, halted(e))
}

func TestAFailedDeleteKeepsTheChat(t *testing.T) {
	e, net, chat := withRequest(t)
	net.FailRequests(errors.New("offline"))
	require.Error(t, e.DeleteRequest(ctx, chat.ID))
	require.True(t, onlyChat(t, e).Request)
	require.Len(t, messages(t, e, chat.ID), 1)
}

func TestAnAccountErrorOnAcceptHalts(t *testing.T) {
	e, net, chat := withRequest(t)
	net.FailRequests(httpclient.ErrCheckpointRequired)
	require.Error(t, e.AcceptRequest(ctx, chat.ID))
	is, code := e.Halted()
	require.True(t, is)
	require.Equal(t, "checkpoint", code)
}

func TestDeletingARequestRemovesIt(t *testing.T) {
	dir, net, s := t.TempDir(), fakenet.New(), &sink{}
	e := open(t, dir, net, s)
	require.NoError(t, net.AddLogin(ctx))
	request := fakenet.ChatSpec{Direct: true, Request: true}
	net.AddChat("r1", request)
	net.Deliver("r1", "m1", "eve", "hi")
	chatID := onlyChat(t, e).ID
	s.mu.Lock()
	s.events = nil
	s.mu.Unlock()

	require.NoError(t, e.DeleteRequest(ctx, chatID))
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	require.Empty(t, chats)
	require.Empty(t, messages(t, e, chatID))
	require.Equal(t, []string{"r1"}, net.Deleted())
	require.True(t, s.has(localmatrix.Event{Type: "chat", ChatID: chatID}))

	net.AddChat("r1", request)
	net.Deliver("r1", "m2", "eve", "hi again")
	chat := onlyChat(t, e)
	require.True(t, chat.Request)
	list := messages(t, e, chat.ID)
	require.Len(t, list, 1)
	require.Equal(t, "hi again", list[0].Body)
}

func TestOnlyRequestsCanBeDeleted(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	require.ErrorIs(t, e.DeleteRequest(ctx, onlyChat(t, e).ID), ErrNotRequest)
	require.Empty(t, net.Deleted())
	onlyChat(t, e)
}

func TestAcceptingAnOrdinaryChatSendsNothing(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	require.NoError(t, e.AcceptRequest(ctx, onlyChat(t, e).ID))
	require.Empty(t, net.Accepted())
}

func TestMuteComesFromTheNetwork(t *testing.T) {
	e, net, _ := loggedIn(t)
	mute := func(until time.Time) {
		net.AddChat("c1", fakenet.ChatSpec{Direct: true, MutedUntil: until})
	}
	mute(event.MutedForever)
	require.True(t, onlyChat(t, e).Muted)
	mute(bridgev2.Unmuted)
	require.False(t, onlyChat(t, e).Muted)
	mute(time.Now().Add(time.Second))
	require.True(t, onlyChat(t, e).Muted)
	require.Eventually(t, func() bool { return !onlyChat(t, e).Muted }, 3*time.Second, 50*time.Millisecond)
}

func TestReadingElsewhereClearsUnread(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	require.True(t, onlyChat(t, e).Unread)
	net.DeliverReadReceipt("c1", "m1")
	require.False(t, onlyChat(t, e).Unread)
}

func TestOpeningClearsUnreadEvenWhenHalted(t *testing.T) {
	dir, net, s := t.TempDir(), fakenet.New(), &sink{}
	e := open(t, dir, net, s)
	require.NoError(t, net.AddLogin(ctx))
	net.AddChat("c1", fakenet.ChatSpec{Direct: true, MutedUntil: event.MutedForever})
	net.Deliver("c1", "m1", "bob", "hi")
	chatID := onlyChat(t, e).ID
	net.SetState(status.BridgeState{StateEvent: status.StateBadCredentials, Error: "fb-checkpoint"})
	require.Eventually(t, func() bool { return halted(e) }, 5*time.Second, 10*time.Millisecond)

	require.ErrorIs(t, e.MarkRead(ctx, chatID), ErrHalted)
	chat := onlyChat(t, e)
	require.False(t, chat.Unread)
	require.True(t, chat.Muted)
	require.True(t, s.has(localmatrix.Event{Type: "read", ChatID: chatID}))
	require.Empty(t, net.ReadReceipts())
}

func TestEachDirectChatHasAPerson(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.AddChat("dm", fakenet.ChatSpec{Direct: true})
	net.AddChat("group", fakenet.ChatSpec{})
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	require.Len(t, chats, 2)
	for _, chat := range chats {
		_, found, err := e.st.Person(ctx, store.NetworkMessenger, chat.ID)
		require.NoError(t, err)
		require.Equal(t, chat.Name == "dm", found, chat.Name)
	}
}

// Milestone 1 stored requests as chats, and the bridge does not tell again what
// it already recorded.
func TestARequestStoredBeforeTheUpgradeStaysARequest(t *testing.T) {
	dir, net, s := t.TempDir(), fakenet.New(), &sink{}
	e := open(t, dir, net, s)
	require.NoError(t, net.AddLogin(ctx))
	spec := fakenet.ChatSpec{Direct: true, Request: true}
	net.AddChat("r1", spec)
	net.Deliver("r1", "m1", "eve", "hi")
	require.True(t, onlyChat(t, e).Request)
	// Back to what version 1 left behind.
	for _, query := range []string{
		"ALTER TABLE um_chat DROP COLUMN folded_name",
		"DROP TABLE um_message_fts",
		"DROP TRIGGER um_message_fts_insert",
		"DROP TRIGGER um_message_fts_update",
		"DROP TRIGGER um_message_fts_delete",
		"DROP TRIGGER um_media_fts_insert",
		"DROP TRIGGER um_media_fts_update",
		"DROP TRIGGER um_media_fts_delete",
		"ALTER TABLE um_message DROP COLUMN folded",
		"ALTER TABLE um_message DROP COLUMN notice",
		"DROP TABLE um_receipt_owed", "DROP TABLE um_call", "DROP TABLE um_seen", "DROP TABLE um_timed", "DROP TRIGGER um_call_gone",
		"DROP TABLE um_unlinked",
		"DROP TABLE um_folder_chat",
		"DROP TABLE um_folder_person",
		"DROP TABLE um_folder",
		"DROP TABLE um_pin_person",
		"DROP TABLE um_snooze_person",
		"DROP TABLE um_pin",
		"DROP TABLE um_snooze",
		"DROP TABLE um_scheduled",
		"ALTER TABLE um_chat DROP COLUMN unread",
		"ALTER TABLE um_chat DROP COLUMN request",
		"DROP TABLE um_dismissed",
		"DROP TABLE um_picture",
		"DROP TABLE um_person_chat",
		"DROP TABLE um_person",
		"DROP TABLE um_media",
		"DROP TABLE um_reaction",
		"DROP INDEX um_message_reply_idx",
		"ALTER TABLE um_message DROP COLUMN reply_to",
		"ALTER TABLE um_message DROP COLUMN reply_gone",
		"ALTER TABLE um_message DROP COLUMN edited",
		"ALTER TABLE um_message DROP COLUMN unsent",
		"UPDATE um_version SET version = 1",
	} {
		_, err := e.db.Exec(ctx, query)
		require.NoError(t, err, query)
	}
	e.Close()

	e = open(t, dir, net, s)
	net.AddChat("r1", spec) // the resync after connecting
	chat := onlyChat(t, e)
	require.True(t, chat.Request)
	require.NoError(t, e.MarkRead(ctx, chat.ID))
	require.Empty(t, net.ReadReceipts())
	_, err := e.Send(ctx, chat.ID, "who?")
	require.ErrorIs(t, err, ErrRequest)
}

func TestARequestDeletedElsewhereCanBeDeletedHere(t *testing.T) {
	e, net, chat := withRequest(t)
	net.DeleteElsewhere("r1")
	require.NoError(t, e.DeleteRequest(ctx, chat.ID))
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	require.Empty(t, chats)
}

// Messenger has both kinds, and turns a plain chat into an encrypted one. A
// chat whose kind is not known is not called encrypted.
func TestAChatSaysWhetherItIsEndToEndEncrypted(t *testing.T) {
	for kind, want := range map[table.ThreadType]bool{
		table.ONE_TO_ONE:                   false,
		table.GROUP_THREAD:                 false,
		table.UNKNOWN_THREAD_TYPE:          false,
		table.ENCRYPTED_OVER_WA_ONE_TO_ONE: true,
		table.ENCRYPTED_OVER_WA_GROUP:      true,
	} {
		e, net, _ := withChats(t)
		net.DeliverEmptyChat("c1", kind)
		require.Equal(t, want, onlyChat(t, e).Encrypted, "thread type %d", kind)
		require.Equal(t, want, people(t, e)[0].Members[0].Encrypted, "thread type %d", kind)
	}
}
