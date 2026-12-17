package core

import (
	"errors"
	"testing"

	"github.com/stretchr/testify/require"

	"unifiedmessenger/engine/fakenet"
	"unifiedmessenger/engine/store"
)

// twoDirectChats is a logged-in engine with a one-to-one chat "anna" and one
// "anna2", each with a message, and the stored chats by name.
func twoDirectChats(t *testing.T) (*Engine, *fakenet.Network, map[string]store.Chat) {
	t.Helper()
	e, net, _ := loggedIn(t)
	for _, name := range []string{"anna", "anna2"} {
		net.AddChat(name, fakenet.ChatSpec{Direct: true})
		net.Deliver(name, "m-"+name, "them", "hi from "+name)
	}
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	require.Len(t, chats, 2)
	byName := map[string]store.Chat{}
	for _, c := range chats {
		byName[c.Name] = c
	}
	return e, net, byName
}

// loadAllHistory fetches until the network has nothing older for the chats.
func loadAllHistory(t *testing.T, e *Engine, net *fakenet.Network, chats ...store.Chat) {
	t.Helper()
	for _, c := range chats {
		net.EndHistory(c.Name)
		require.False(t, loadOlder(t, e, c.ID))
		require.True(t, loadOlder(t, e, c.ID))
	}
}

func ref(c store.Chat) store.ChatRef {
	return store.ChatRef{Network: store.NetworkMessenger, ChatID: c.ID}
}

func personOf(t *testing.T, e *Engine, c store.Chat) int64 {
	t.Helper()
	id, err := e.PersonOf(ctx, ref(c))
	require.NoError(t, err)
	return id
}

func thread(t *testing.T, e *Engine, person int64) store.ThreadPage {
	t.Helper()
	page, err := e.PersonMessages(ctx, person, 0, "")
	require.NoError(t, err)
	return page
}

func TestLinkedChatsShowOneThreadAndStayTwoChats(t *testing.T) {
	e, net, c := twoDirectChats(t)
	net.Deliver("anna", "m2", "them", "second")
	loadAllHistory(t, e, net, c["anna"], c["anna2"])
	require.NoError(t, e.LinkChats(ctx, ref(c["anna"]), ref(c["anna2"])))

	person := personOf(t, e, c["anna"])
	require.Equal(t, person, personOf(t, e, c["anna2"]))
	var bodies []string
	for _, m := range thread(t, e, person).Messages {
		bodies = append(bodies, m.Body)
	}
	require.Subset(t, bodies, []string{"hi from anna", "hi from anna2", "second"})
	require.Len(t, bodies, len(messages(t, e, c["anna"].ID))+len(messages(t, e, c["anna2"].ID)))
	require.Len(t, messages(t, e, c["anna"].ID), 4, "each chat still has its own messages")
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	require.Len(t, chats, 2)
}

func TestLinkChatsRefusesWhatHasNoPerson(t *testing.T) {
	e, net, c := twoDirectChats(t)
	net.AddChat("team", fakenet.ChatSpec{})
	net.Deliver("team", "g1", "them", "hello all")
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	var group store.Chat
	for _, chat := range chats {
		if chat.Name == "team" {
			group = chat
		}
	}
	require.NotEmpty(t, group.ID)
	require.ErrorIs(t, e.LinkChats(ctx, ref(c["anna"]), ref(group)), ErrNotLinkable)
	require.ErrorIs(t, e.LinkChats(ctx, ref(c["anna"]), store.ChatRef{Network: "telegram", ChatID: "never-linked"}), ErrNotLinkable)
	require.NotEqual(t, personOf(t, e, c["anna"]), personOf(t, e, c["anna2"]))
}

func TestLinkingARequestAcceptsItOnTheNetwork(t *testing.T) {
	e, net, c := twoDirectChats(t)
	net.AddChat("r1", fakenet.ChatSpec{Direct: true, Request: true})
	net.Deliver("r1", "mr", "eve", "hi")
	var request store.Chat
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	for _, chat := range chats {
		if chat.Request {
			request = chat
		}
	}
	require.NotEmpty(t, request.ID)
	require.NoError(t, e.LinkChats(ctx, ref(c["anna"]), ref(request)))
	require.Equal(t, []string{"r1"}, net.Accepted())
	chats, err = e.Chats(ctx)
	require.NoError(t, err)
	for _, chat := range chats {
		require.False(t, chat.Request)
	}
}

func TestARequestThatFailsToAcceptIsNotLinked(t *testing.T) {
	e, net, c := twoDirectChats(t)
	net.AddChat("r1", fakenet.ChatSpec{Direct: true, Request: true})
	net.Deliver("r1", "mr", "eve", "hi")
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	var request store.Chat
	for _, chat := range chats {
		if chat.Request {
			request = chat
		}
	}
	net.FailRequests(errors.New("offline"))
	require.Error(t, e.LinkChats(ctx, ref(c["anna"]), ref(request)))
	require.NotEqual(t, personOf(t, e, c["anna"]), personOf(t, e, request))
}

func TestSplitChatLosesNoMessage(t *testing.T) {
	e, _, c := twoDirectChats(t)
	require.NoError(t, e.LinkChats(ctx, ref(c["anna"]), ref(c["anna2"])))
	require.NoError(t, e.SplitChat(ctx, ref(c["anna2"])))
	require.NotEqual(t, personOf(t, e, c["anna"]), personOf(t, e, c["anna2"]))
	require.Len(t, thread(t, e, personOf(t, e, c["anna"])).Messages, 1)
	require.Len(t, thread(t, e, personOf(t, e, c["anna2"])).Messages, 1)
	require.Len(t, messages(t, e, c["anna2"].ID), 1)
}

func TestMarkPersonReadReadsEveryChatAndTellsEachNetwork(t *testing.T) {
	e, net, c := twoDirectChats(t)
	require.NoError(t, e.LinkChats(ctx, ref(c["anna"]), ref(c["anna2"])))
	require.NoError(t, e.MarkPersonRead(ctx, personOf(t, e, c["anna"])))
	require.ElementsMatch(t, []string{"m-anna", "m-anna2"}, net.ReadReceipts())
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	for _, chat := range chats {
		require.False(t, chat.Unread, chat.Name)
	}
}

func TestMarkPersonReadLeavesOtherPeopleUnread(t *testing.T) {
	e, net, c := twoDirectChats(t)
	require.NoError(t, e.MarkPersonRead(ctx, personOf(t, e, c["anna"])))
	require.Equal(t, []string{"m-anna"}, net.ReadReceipts())
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	for _, chat := range chats {
		require.Equal(t, chat.Name == "anna2", chat.Unread, chat.Name)
	}
}

func TestThreadWaitsForAChatThatCanLoadOlder(t *testing.T) {
	e, net, c := twoDirectChats(t)
	require.NoError(t, e.LinkChats(ctx, ref(c["anna"]), ref(c["anna2"])))
	person := personOf(t, e, c["anna"])

	// anna2 wrote last, so its oldest message is the newer of the two. Nothing
	// older than it shows until it has loaded.
	page := thread(t, e, person)
	require.Equal(t, []string{c["anna2"].ID}, page.Behind)
	require.Len(t, page.Messages, 1)
	require.Equal(t, c["anna2"].ID, page.Messages[0].ChatID)

	loadAllHistory(t, e, net, c["anna2"])
	page = thread(t, e, person)
	require.Equal(t, []string{c["anna"].ID}, page.Behind, "now anna is the one behind")
	loadAllHistory(t, e, net, c["anna"])
	page = thread(t, e, person)
	require.Empty(t, page.Behind)
	require.Len(t, page.Messages, len(messages(t, e, c["anna"].ID))+len(messages(t, e, c["anna2"].ID)))
}
