package instagram_test

import (
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"unifiedmessenger/engine/fakenet"
)

func TestSharedReelIsTextWithItsLink(t *testing.T) {
	a := newAccount(t)
	a.net.DeliverShare("bob", "m1", "bob", "Funny cat", "https://www.instagram.com/reel/abc/?igsh=tracking")
	list := a.waitMessages(t, a.onlyChat(t).ID, 1)

	assert.Equal(t, "Funny cat\n\nhttps://www.instagram.com/reel/abc/", list[0].Body)
	assert.Nil(t, list[0].Media, "no preview image row")
	assert.Empty(t, a.net.Downloads(), "nothing is fetched for a share")
}

func TestSharedPostWithoutALinkKeepsItsTitle(t *testing.T) {
	a := newAccount(t)
	a.net.DeliverShare("bob", "m1", "bob", "Only a title", "")
	list := a.waitMessages(t, a.onlyChat(t).ID, 1)
	// Without a link it is no share, and the connector's text is kept as it is.
	assert.Contains(t, list[0].Body, "Only a title")
	assert.Nil(t, list[0].Media)
}

func TestSharedPostHostileLinkIsNotKept(t *testing.T) {
	a := newAccount(t)
	a.net.DeliverShare("bob", "m1", "bob", "Click me", "javascript:alert(1)")
	list := a.waitMessages(t, a.onlyChat(t).ID, 1)
	assert.NotContains(t, list[0].Body, "javascript:")
	assert.Contains(t, list[0].Body, "Click me")
}

func TestOrdinaryMessageWithALinkIsUnchanged(t *testing.T) {
	a := newAccount(t)
	a.net.Deliver("bob", "m1", "bob", "look https://www.instagram.com/p/x/?a=b")
	list := a.waitMessages(t, a.onlyChat(t).ID, 1)
	assert.Equal(t, "look https://www.instagram.com/p/x/?a=b", list[0].Body)
}

func TestShareInARequestStaysInTheRequest(t *testing.T) {
	a := newAccount(t)
	a.net.AddChat("r1", fakenet.ChatSpec{Direct: true, Request: true})
	a.net.DeliverShare("r1", "m1", "eve", "Spam", "https://www.instagram.com/p/x/")
	chat := a.onlyChat(t)
	assert.True(t, chat.Request)
	require.Len(t, a.waitMessages(t, chat.ID, 1), 1)
}

func TestShareIsStoredOnceWhenSeenTwice(t *testing.T) {
	a := newAccount(t)
	for range 2 {
		a.net.DeliverShare("bob", "m1", "bob", "Dup", "https://www.instagram.com/p/x/")
	}
	a.waitMessages(t, a.onlyChat(t).ID, 1)
}
