package instagram_test

import (
	"context"
	"errors"
	"fmt"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/dgw"

	"unifiedmessenger/engine/core"
	"unifiedmessenger/engine/fakenet"
)

var (
	alice  = fakenet.Person{ID: "101", Name: "Alice Example"}
	bogdan = fakenet.Person{ID: "102", Name: "Bogdan Example"}
)

// found is an account that has searched up alice and bogdan.
func found(t *testing.T) *account {
	t.Helper()
	a := newAccount(t)
	a.net.SetPeople(alice, bogdan)
	_, err := a.e.Search(ctx, "example")
	require.NoError(t, err)
	return a
}

func TestBlankSearchMakesNoRequest(t *testing.T) {
	a := newAccount(t)
	for _, query := range []string{"", "  ", "\n\t"} {
		people, err := a.e.Search(ctx, query)
		require.NoError(t, err)
		assert.Empty(t, people)
	}
	assert.Empty(t, a.net.Searches())
}

func TestSearchThenStartChat(t *testing.T) {
	a := found(t)
	assert.Equal(t, []string{"example"}, a.net.Searches())

	chatID, err := a.e.StartChat(ctx, alice.ID)
	require.NoError(t, err)
	chat := a.onlyChat(t)
	assert.Equal(t, chatID, chat.ID)
	assert.Equal(t, alice.Name, chat.Name)
	assert.False(t, chat.IsGroup)
	assert.Equal(t, "instagram", chat.Network)

	again, err := a.e.StartChat(ctx, alice.ID)
	require.NoError(t, err)
	assert.Equal(t, chatID, again)
	assert.Equal(t, []string{alice.ID}, a.net.Resolves(), "one request for the chat")
}

func TestStartChatOfAnUnsearchedPersonIsRefused(t *testing.T) {
	a := newAccount(t)
	_, err := a.e.StartChat(ctx, "999")
	assert.ErrorIs(t, err, core.ErrUnknownPerson)
	assert.Empty(t, a.net.Resolves())
}

func TestAChatTheOwnerStartedIsNotARequest(t *testing.T) {
	a := found(t)
	_, err := a.e.StartChat(ctx, alice.ID)
	require.NoError(t, err)
	assert.False(t, a.onlyChat(t).Request)
}

func TestGroupNeedsNameAndTwoPeople(t *testing.T) {
	a := found(t)
	for _, g := range []struct {
		name   string
		people []string
	}{
		{"", []string{alice.ID, bogdan.ID}},
		{"Trip", nil},
		{"Trip", []string{alice.ID}},
		{"Trip", []string{alice.ID, alice.ID}},
	} {
		_, err := a.e.CreateGroup(ctx, g.name, g.people)
		assert.ErrorIs(t, err, core.ErrGroupNeeds, "%q %v", g.name, g.people)
	}
	assert.Empty(t, a.net.Groups())
}

func TestGroupIsCreatedOnceAndNamed(t *testing.T) {
	a := found(t)
	chatID, err := a.e.CreateGroup(ctx, " Trip ", []string{alice.ID, bogdan.ID})
	require.NoError(t, err)

	chat := a.onlyChat(t)
	assert.Equal(t, chatID, chat.ID)
	assert.Equal(t, "Trip", chat.Name)
	assert.True(t, chat.IsGroup)
	assert.Equal(t, [][]string{{alice.ID, bogdan.ID}}, a.net.Groups())
	assert.Equal(t, []string{"Trip"}, a.net.Renames())
}

func TestGroupMaybeCreatedAfterAnAmbiguousFailure(t *testing.T) {
	for name, c := range map[string]struct {
		err   error
		maybe bool
	}{
		"no answer": {context.DeadlineExceeded, true},
		"not sent":  {fmt.Errorf("request: %w", dgw.ErrSocketNotOpen), false},
	} {
		t.Run(name, func(t *testing.T) {
			a := found(t)
			a.net.FailCreates(c.err)
			_, err := a.e.CreateGroup(ctx, "Trip", []string{alice.ID, bogdan.ID})
			require.ErrorIs(t, err, c.err)
			assert.Equal(t, c.maybe, errors.Is(err, core.ErrGroupMaybeCreated))
			assert.Len(t, a.net.Groups(), 1, "never asked again by itself")
		})
	}
}

// The same chat ID on two networks: a message goes to the engine of the chat.
func TestSendingFromTheRightEngine(t *testing.T) {
	ig := newAccount(t)
	messenger := fakenet.New()
	me, err := core.Open(ctx, core.Config{DataDir: t.TempDir(), Key: make([]byte, 32), Network: messenger, ConnectWindow: time.Millisecond})
	require.NoError(t, err)
	t.Cleanup(me.Close)
	<-me.Started()
	require.NoError(t, messenger.AddLogin(ctx))

	messenger.Deliver("c1", "m1", "bob", "hi")
	igChat := ig.chat(t)
	require.Eventually(t, func() bool { chats, _ := me.Chats(ctx); return len(chats) == 1 }, 5*time.Second, 10*time.Millisecond)
	chats, _ := me.Chats(ctx)

	_, err = ig.e.Send(ctx, igChat, "from instagram")
	require.NoError(t, err)
	require.Eventually(t, func() bool { return len(ig.net.Sent()) == 1 }, 5*time.Second, 10*time.Millisecond)
	assert.Empty(t, messenger.Sent())

	_, err = me.Send(ctx, chats[0].ID, "from messenger")
	require.NoError(t, err)
	require.Eventually(t, func() bool { return len(messenger.Sent()) == 1 }, 5*time.Second, 10*time.Millisecond)
	assert.Equal(t, []string{"from instagram"}, ig.net.Sent())
}
