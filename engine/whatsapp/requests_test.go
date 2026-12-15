package whatsapp_test

import (
	"context"
	"errors"
	"sync/atomic"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/networkid"

	"unifiedmessenger/engine/core"
	"unifiedmessenger/engine/fakewa"
	"unifiedmessenger/engine/localmatrix"
	"unifiedmessenger/engine/store"
	"unifiedmessenger/engine/whatsapp"
)

// inbox is a linked account that has the request policy.
type inbox struct {
	*account
	// onMessage runs for each message event, with the engine, before it returns.
	onMessage atomic.Pointer[func(*core.Engine, localmatrix.Event)]
}

func openInbox(t *testing.T, profile *core.Profile) *inbox {
	t.Helper()
	in := &inbox{account: &account{net: fakewa.New(), dir: t.TempDir(), events: &events{}}}
	var engine atomic.Pointer[core.Engine]
	e, err := core.Open(ctx, core.Config{
		DataDir: in.dir, Key: make([]byte, 32), Network: in.net, Profile: profile, ConnectWindow: time.Millisecond,
		Sink: func(evt localmatrix.Event) {
			in.events.add(evt)
			if hook, e := in.onMessage.Load(), engine.Load(); hook != nil && e != nil && evt.Type == "message" {
				(*hook)(e, evt)
			}
		},
	})
	require.NoError(t, err)
	engine.Store(e)
	t.Cleanup(e.Close)
	<-e.Started()
	in.e = e
	require.NoError(t, in.net.AddLogin(ctx))
	return in
}

func newInbox(t *testing.T) *inbox {
	t.Helper()
	return openInbox(t, whatsapp.Profile("whatsapp1"))
}

// write receives a message from someone in a one-to-one chat with the ID of the
// person, and returns the chat once the message is stored.
func (in *inbox) write(t *testing.T, who, msgID, text string) store.Chat {
	t.Helper()
	in.net.AddChat(who, fakewa.ChatSpec{Direct: true})
	in.net.Deliver(who, msgID, who, text)
	return in.chatWith(t, text)
}

// chatWith returns the only chat, once it holds a message with the text.
func (in *inbox) chatWith(t *testing.T, text string) store.Chat {
	t.Helper()
	var chat store.Chat
	require.Eventually(t, func() bool {
		list, err := in.e.Chats(ctx)
		if err != nil || len(list) != 1 {
			return false
		}
		messages, err := in.e.Messages(ctx, list[0].ID, 0, "")
		if err != nil {
			return false
		}
		for _, m := range messages {
			if m.Body == text {
				chat = list[0]
				return true
			}
		}
		return false
	}, 5*time.Second, 10*time.Millisecond)
	return chat
}

func (in *inbox) texts(t *testing.T, chatID string, n int) []store.Message {
	t.Helper()
	var list []store.Message
	require.Eventually(t, func() bool {
		var err error
		list, err = in.e.Messages(ctx, chatID, 0, "")
		return err == nil && len(list) == n
	}, 5*time.Second, 10*time.Millisecond)
	return list
}

func (in *inbox) chat(t *testing.T) store.Chat {
	t.Helper()
	list, err := in.e.Chats(ctx)
	require.NoError(t, err)
	require.Len(t, list, 1)
	return list[0]
}

// waitText waits for a message with the text. The store's IDs are not the
// network's, so the tests find a message by its text.
func (in *inbox) waitText(t *testing.T, chatID, text string) {
	t.Helper()
	require.Eventually(t, func() bool {
		messages, err := in.e.Messages(ctx, chatID, 0, "")
		if err != nil {
			return false
		}
		for _, m := range messages {
			if m.Body == text {
				return true
			}
		}
		return false
	}, 5*time.Second, 10*time.Millisecond)
}

func (s *events) reset() {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.list = nil
}

func TestStrangerIsARequest(t *testing.T) {
	in := newInbox(t)
	chat := in.write(t, "bob", "hi", "hi")
	assert.True(t, chat.Request)
	assert.True(t, chat.Unread)
	assert.False(t, chat.IsGroup)
}

func TestContactIsNotARequest(t *testing.T) {
	in := newInbox(t)
	in.net.AddContact("bob", "Bob")
	assert.False(t, in.write(t, "bob", "hi", "hi").Request)
}

func TestGroupIsNeverARequest(t *testing.T) {
	in := newInbox(t)
	in.net.AddChat("g1", fakewa.ChatSpec{})
	in.net.Deliver("g1", "m1", "bob", "hi")
	chat := in.chatWith(t, "hi")
	require.True(t, chat.IsGroup)
	assert.False(t, chat.Request)
}

func TestOwnerWroteBeforeIsNotARequest(t *testing.T) {
	in := newInbox(t)
	in.net.SetOwnerWrote("bob", true)
	assert.False(t, in.write(t, "bob", "hi", "hi").Request)
}

func TestChatWithYourselfIsNotARequest(t *testing.T) {
	in := newInbox(t)
	own := "15550100001@s.whatsapp.net"
	chat := in.write(t, own, "note", "note to self")
	assert.False(t, chat.Request)
}

func TestOwnMessageFromAnotherDeviceClearsIt(t *testing.T) {
	in := newInbox(t)
	chat := in.write(t, "bob", "m1", "hi")
	require.True(t, chat.Request)

	in.net.DeliverOwn("bob", "m2", "hello bob")
	in.waitText(t, chat.ID, "hello bob")
	assert.False(t, in.chat(t).Request)
}

func TestSenderBecomingAContactClearsItOnNextMessage(t *testing.T) {
	in := newInbox(t)
	chat := in.write(t, "bob", "m1", "hi")
	require.True(t, chat.Request)

	in.net.AddContact("bob", "Bob")
	// Nothing is asked until they write.
	assert.True(t, in.chat(t).Request)
	in.net.Deliver("bob", "m2", "bob", "it is me")
	in.waitText(t, chat.ID, "it is me")
	assert.False(t, in.chat(t).Request)
}

func TestStrangerStaysARequestWhileTheyKeepWriting(t *testing.T) {
	in := newInbox(t)
	chat := in.write(t, "bob", "m1", "hi")
	in.net.Deliver("bob", "m2", "bob", "hello?")
	in.waitText(t, chat.ID, "hello?")
	assert.True(t, in.chat(t).Request)
}

// The app decides on a notification when it hears of a message, so the chat
// must already say it is a request.
func TestRequestDoesNotNotify(t *testing.T) {
	in := newInbox(t)
	var seen, notified []bool
	hook := func(e *core.Engine, evt localmatrix.Event) {
		chats, err := e.Chats(ctx)
		if err != nil || len(chats) != 1 {
			return
		}
		seen = append(seen, chats[0].Request)
		notified = append(notified, evt.Notify)
	}
	in.onMessage.Store(&hook)
	in.write(t, "bob", "m1", "hi")

	require.Eventually(t, func() bool { return len(seen) > 0 }, 5*time.Second, 10*time.Millisecond)
	for i := range seen {
		assert.True(t, seen[i], "the chat was not a request when its message was announced")
	}
	// The connector says the message is new: it is the chat that holds it back.
	assert.Contains(t, notified, true)
}

func TestOpeningARequestSendsNoReceipt(t *testing.T) {
	in := newInbox(t)
	chat := in.write(t, "bob", "m1", "hi")
	require.NoError(t, in.e.MarkRead(ctx, chat.ID))
	assert.Empty(t, in.net.ReadReceipts())
	assert.False(t, in.chat(t).Unread)
}

func TestReplyToARequestRefused(t *testing.T) {
	in := newInbox(t)
	chat := in.write(t, "bob", "m1", "hi")
	_, err := in.e.Send(ctx, chat.ID, "who?")
	require.ErrorIs(t, err, core.ErrRequest)
	assert.Zero(t, in.net.Attempts())
	in.texts(t, chat.ID, 1)
}

func TestAcceptMovesToAllWithoutNetwork(t *testing.T) {
	in := newInbox(t)
	chat := in.write(t, "bob", "m1", "hi")
	in.events.reset()

	require.NoError(t, in.e.AcceptRequest(ctx, chat.ID))
	assert.False(t, in.chat(t).Request)
	assert.True(t, in.events.saw(func(e localmatrix.Event) bool { return e.Type == "chat" && e.ChatID == chat.ID }))
	// Nothing was sent, not even a receipt.
	assert.Zero(t, in.net.Attempts())
	assert.Empty(t, in.net.ReadReceipts())

	_, err := in.e.Send(ctx, chat.ID, "hello")
	require.NoError(t, err)
	assert.Equal(t, []string{"hello"}, in.net.Sent())
}

func TestAcceptedChatStaysAcceptedOnNextMessage(t *testing.T) {
	in := newInbox(t)
	chat := in.write(t, "bob", "m1", "hi")
	require.NoError(t, in.e.AcceptRequest(ctx, chat.ID))

	in.net.Deliver("bob", "m2", "bob", "thanks")
	in.waitText(t, chat.ID, "thanks")
	assert.False(t, in.chat(t).Request)
	// Told again about the chat, the bridge does not undo it either.
	in.net.AddChat("bob", fakewa.ChatSpec{Direct: true})
	in.net.Deliver("bob", "m3", "bob", "still there?")
	in.waitText(t, chat.ID, "still there?")
	assert.False(t, in.chat(t).Request)
}

func TestAcceptingAnOrdinaryChatChangesNothing(t *testing.T) {
	in := newInbox(t)
	in.net.AddContact("bob", "Bob")
	chat := in.write(t, "bob", "m1", "hi")
	require.NoError(t, in.e.AcceptRequest(ctx, chat.ID))
	assert.False(t, in.chat(t).Request)
	require.ErrorIs(t, in.e.AcceptRequest(ctx, "!nobody:local"), core.ErrUnknownChat)
}

func TestDeleteIsLocal(t *testing.T) {
	in := newInbox(t)
	chat := in.write(t, "bob", "m1", "hi")
	in.events.reset()

	require.NoError(t, in.e.DeleteRequest(ctx, chat.ID))
	list, err := in.e.Chats(ctx)
	require.NoError(t, err)
	assert.Empty(t, list)
	assert.True(t, in.events.saw(func(e localmatrix.Event) bool { return e.Type == "chat" && e.ChatID == chat.ID }))
	assert.Zero(t, in.net.Attempts())
	assert.Empty(t, in.net.ReadReceipts())
}

func TestOnlyARequestCanBeDeleted(t *testing.T) {
	in := newInbox(t)
	in.net.AddContact("bob", "Bob")
	chat := in.write(t, "bob", "m1", "hi")
	require.ErrorIs(t, in.e.DeleteRequest(ctx, chat.ID), core.ErrNotRequest)
	in.chat(t)
}

func TestDeletedRequestReturnsWhenTheyWriteAgain(t *testing.T) {
	in := newInbox(t)
	chat := in.write(t, "bob", "m1", "hi")
	require.NoError(t, in.e.DeleteRequest(ctx, chat.ID))

	in.net.AddChat("bob", fakewa.ChatSpec{Direct: true})
	in.net.Deliver("bob", "m2", "bob", "hi again")
	again := in.chatWith(t, "hi again")
	assert.True(t, again.Request)
	assert.Equal(t, "bob", again.Name)
	messages := in.texts(t, again.ID, 1)
	assert.Equal(t, "hi again", messages[0].Body)
}

// failing is an address book that cannot be read.
type failing struct{}

func (failing) IsAddressBookContact(context.Context, networkid.PortalID) (bool, error) {
	return false, errors.New("no address book")
}

func (failing) OwnerWroteInHistory(context.Context, networkid.PortalID) (bool, error) {
	return true, errors.New("no history")
}

func withContacts(contacts func(*bridgev2.UserLogin) whatsapp.Contacts) *core.Profile {
	profile := whatsapp.Profile("whatsapp1")
	profile.Requests = func(br *bridgev2.Bridge) localmatrix.RequestPolicy {
		return whatsapp.NewRequests(br, contacts)
	}
	return profile
}

func TestPolicyErrorKeepsARequest(t *testing.T) {
	in := openInbox(t, withContacts(func(*bridgev2.UserLogin) whatsapp.Contacts { return failing{} }))
	in.net.AddContact("bob", "Bob")
	chat := in.write(t, "bob", "m1", "hi")
	assert.True(t, chat.Request)
	_, err := in.e.Send(ctx, chat.ID, "x")
	require.ErrorIs(t, err, core.ErrRequest)
}

func TestNoContactsForTheLoginKeepsARequest(t *testing.T) {
	in := openInbox(t, withContacts(func(*bridgev2.UserLogin) whatsapp.Contacts { return nil }))
	in.net.AddContact("bob", "Bob")
	assert.True(t, in.write(t, "bob", "m1", "hi").Request)
}

func TestTheLoginsOwnClientIsAskedByDefault(t *testing.T) {
	// fakewa's client has the two methods, so Profile needs nothing else.
	in := newInbox(t)
	in.net.AddContact("bob", "Bob")
	assert.False(t, in.write(t, "bob", "m1", "hi").Request)
}
