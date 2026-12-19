package core

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/dgw"
	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"

	"unifiedmessenger/engine/fakenet"
)

var (
	alice  = fakenet.Person{ID: "101", Name: "Alice Example"}
	bogdan = fakenet.Person{ID: "102", Name: "Bogdan Example"}
)

// found returns an engine that has searched up alice and bogdan.
func found(t *testing.T) (*Engine, *fakenet.Network, string) {
	t.Helper()
	e, net, dir := loggedIn(t)
	net.SetPeople(alice, bogdan)
	_, err := e.Search(ctx, "example")
	require.NoError(t, err)
	return e, net, dir
}

func requireNoChat(t *testing.T, e *Engine) {
	t.Helper()
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	require.Empty(t, chats)
}

func TestBlankSearchMakesNoRequest(t *testing.T) {
	e, net, _ := loggedIn(t)
	for _, query := range []string{"", "  ", "\n\t"} {
		people, err := e.Search(ctx, query)
		require.NoError(t, err)
		require.Empty(t, people)
	}
	require.Empty(t, net.Searches())
}

func TestSearchReturnsPeople(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.SetPeople(alice, bogdan)

	people, err := e.Search(ctx, " alice ")

	require.NoError(t, err)
	require.Equal(t, []Person{{ID: alice.ID, Name: alice.Name}}, people)
	require.Equal(t, []string{"alice"}, net.Searches())
	require.Empty(t, net.Lookups())
	requireNoChat(t, e)
}

func TestSearchFailureIsNotRepeated(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.FailSearches(errors.New("no answer"))

	_, err := e.Search(ctx, "alice")

	require.Error(t, err)
	require.Len(t, net.Searches(), 1)
}

func TestSearchWarningHalts(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.FailSearches(fmt.Errorf("search: %w", httpclient.ErrCheckpointRequired))

	_, err := e.Search(ctx, "alice")

	require.ErrorIs(t, err, httpclient.ErrCheckpointRequired)
	halted, code := e.Halted()
	require.True(t, halted)
	require.Equal(t, "checkpoint", code)
}

func TestStartChatIsStored(t *testing.T) {
	e, net, _ := found(t)

	chatID, err := e.StartChat(ctx, alice.ID)

	require.NoError(t, err)
	chat := onlyChat(t, e)
	require.Equal(t, chatID, chat.ID)
	require.Equal(t, alice.Name, chat.Name)
	require.False(t, chat.IsGroup)
	require.Equal(t, []string{alice.ID}, net.Resolves())
	require.NotContains(t, net.Lookups(), alice.ID)
	require.Zero(t, net.FetchCount(alice.ID))
}

func TestStartChatTwiceGivesOneChat(t *testing.T) {
	e, net, _ := found(t)

	first, err := e.StartChat(ctx, alice.ID)
	require.NoError(t, err)
	second, err := e.StartChat(ctx, alice.ID)

	require.NoError(t, err)
	require.Equal(t, first, second)
	onlyChat(t, e)
	require.Len(t, net.Resolves(), 1)
}

func TestStartChatWithSomeoneNotFoundMakesNoRequest(t *testing.T) {
	e, net, _ := found(t)
	for _, personID := range []string{"", "999", "alice"} {
		_, err := e.StartChat(ctx, personID)
		require.ErrorIs(t, err, ErrUnknownPerson)
	}
	_, err := e.CreateGroup(ctx, "Trip", []string{alice.ID, "999"})
	require.ErrorIs(t, err, ErrUnknownPerson)
	require.Empty(t, net.Resolves())
	require.Empty(t, net.Groups())
	require.Empty(t, net.Lookups())
}

func TestStartChatFailureIsNotRepeated(t *testing.T) {
	e, net, _ := found(t)
	net.FailCreates(errors.New("no answer"))

	_, err := e.StartChat(ctx, alice.ID)

	require.Error(t, err)
	require.Len(t, net.Resolves(), 1)
	requireNoChat(t, e)
}

// mautrix-meta only logs some errors of creating a chat and reports success.
func TestStartChatWithLoggedWarningStoresNothing(t *testing.T) {
	e, net, _ := found(t)
	net.OnCreate(func() { e.log.Warn().Err(httpclient.ErrCheckpointRequired).Msg("Failed to create WhatsApp DM") })

	_, err := e.StartChat(ctx, alice.ID)

	require.ErrorIs(t, err, ErrHalted)
	requireNoChat(t, e)
}

func TestCreateGroupIsStored(t *testing.T) {
	e, net, _ := found(t)

	chatID, err := e.CreateGroup(ctx, " Trip ", []string{alice.ID, bogdan.ID})

	require.NoError(t, err)
	chat := onlyChat(t, e)
	require.Equal(t, chatID, chat.ID)
	require.Equal(t, "Trip", chat.Name)
	require.True(t, chat.IsGroup)
	require.Equal(t, [][]string{{alice.ID, bogdan.ID}}, net.Groups())
	require.Equal(t, []string{"Trip"}, net.Renames())
	require.NotContains(t, net.Lookups(), alice.ID)
	require.NotContains(t, net.Lookups(), bogdan.ID)
}

func TestGroupNeedsNameAndTwoPeople(t *testing.T) {
	e, net, _ := found(t)
	for _, group := range []struct {
		name   string
		people []string
	}{
		{"", []string{alice.ID, bogdan.ID}},
		{"  ", []string{alice.ID, bogdan.ID}},
		{"Trip", nil},
		{"Trip", []string{alice.ID}},
		{"Trip", []string{alice.ID, alice.ID}},
		{"Trip", []string{alice.ID, "self"}},
	} {
		_, err := e.CreateGroup(ctx, group.name, group.people)
		require.ErrorIs(t, err, ErrGroupNeeds, "%q %v", group.name, group.people)
	}
	require.Empty(t, net.Groups())
	require.Empty(t, net.Renames())
}

func TestFailedGroupSaysWhetherItMayExist(t *testing.T) {
	for _, test := range []struct {
		name  string
		err   error
		maybe bool
	}{
		{"no answer", context.DeadlineExceeded, true},
		{"not sent", fmt.Errorf("request: %w", dgw.ErrSocketNotOpen), false},
	} {
		t.Run(test.name, func(t *testing.T) {
			e, net, _ := found(t)
			net.FailCreates(test.err)

			_, err := e.CreateGroup(ctx, "Trip", []string{alice.ID, bogdan.ID})

			require.ErrorIs(t, err, test.err)
			require.Equal(t, test.maybe, errors.Is(err, ErrGroupMaybeCreated))
			require.Len(t, net.Groups(), 1)
			require.Empty(t, net.Renames())
			requireNoChat(t, e)
		})
	}
}

func TestGroupIsStoredAfterTheCallerGivesUp(t *testing.T) {
	e, net, _ := found(t)
	ctx, cancel := context.WithCancel(ctx)
	net.OnCreate(cancel)

	chatID, err := e.CreateGroup(ctx, "Trip", []string{alice.ID, bogdan.ID})

	require.NoError(t, err)
	require.Equal(t, chatID, onlyChat(t, e).ID)
}

func TestGroupWithoutItsNameStillCounts(t *testing.T) {
	e, net, _ := found(t)
	net.FailRenames(errors.New("no answer"))

	chatID, err := e.CreateGroup(ctx, "Trip", []string{alice.ID, bogdan.ID})

	require.NoError(t, err)
	chat := onlyChat(t, e)
	require.Equal(t, chatID, chat.ID)
	require.Empty(t, chat.Name)
	require.Len(t, net.Groups(), 1)
	require.Len(t, net.Renames(), 1)
}

func TestWarningOnRenameHalts(t *testing.T) {
	e, net, _ := found(t)
	net.FailRenames(fmt.Errorf("rename: %w", httpclient.ErrChallengeRequired))

	_, err := e.CreateGroup(ctx, "Trip", []string{alice.ID, bogdan.ID})

	require.NoError(t, err)
	_, code := e.Halted()
	require.Equal(t, "challenge", code)
}

func TestWarningDuringGroupCreationStopsThere(t *testing.T) {
	e, net, _ := found(t)
	net.OnCreate(func() { e.halt("checkpoint") })

	_, err := e.CreateGroup(ctx, "Trip", []string{alice.ID, bogdan.ID})

	require.ErrorIs(t, err, ErrGroupMaybeCreated)
	require.ErrorIs(t, err, ErrHalted)
	require.Empty(t, net.Renames())
	requireNoChat(t, e)
}

func TestOneCreationAtATime(t *testing.T) {
	e, net, _ := found(t)
	var second, third error
	net.OnCreate(func() {
		net.OnCreate(nil)
		_, second = e.CreateGroup(ctx, "Trip", []string{alice.ID, bogdan.ID})
		_, third = e.StartChat(ctx, alice.ID)
	})

	_, err := e.CreateGroup(ctx, "Trip", []string{alice.ID, bogdan.ID})

	require.NoError(t, err)
	require.ErrorIs(t, second, ErrCreating)
	require.ErrorIs(t, third, ErrCreating)
	require.Len(t, net.Groups(), 1)
	require.Empty(t, net.Resolves())
}

func requireRefused(t *testing.T, e *Engine, net *fakenet.Network, want error) {
	t.Helper()
	searches := len(net.Searches())
	_, err := e.Search(ctx, "alice")
	require.ErrorIs(t, err, want)
	_, err = e.StartChat(ctx, alice.ID)
	require.ErrorIs(t, err, want)
	_, err = e.CreateGroup(ctx, "Trip", []string{alice.ID, bogdan.ID})
	require.ErrorIs(t, err, want)
	require.Len(t, net.Searches(), searches)
	require.Empty(t, net.Resolves())
	require.Empty(t, net.Groups())
	require.Empty(t, net.Renames())
	require.Empty(t, net.Lookups())
}

func TestStoppedEngineMakesNoRequest(t *testing.T) {
	t.Run("halted", func(t *testing.T) {
		e, net, _ := found(t)
		e.halt("checkpoint")
		requireRefused(t, e, net, ErrHalted)
	})
	t.Run("stopped", func(t *testing.T) {
		e, net, _ := found(t)
		e.haltUntilRestart("offline")
		requireRefused(t, e, net, ErrStopped)
	})
	t.Run("connecting", func(t *testing.T) {
		e, net, dir := found(t)
		e.Close()
		defer net.HangOnConnect(nil)()
		cfg := Config{DataDir: dir, Key: make([]byte, 32), Network: net, ConnectWindow: e.cfg.ConnectWindow}
		e, err := Open(ctx, cfg)
		require.NoError(t, err)
		defer e.Close()
		requireRefused(t, e, net, ErrStarting)
	})
}

func TestNamesAndQueriesAreNotLogged(t *testing.T) {
	e, net, dir := found(t)
	require.NoError(t, os.Remove(filepath.Join(dir, userSearchesFile))) // not two searches within the gap
	_, err := e.Search(ctx, "bogd")
	require.NoError(t, err)
	_, err = e.StartChat(ctx, alice.ID)
	require.NoError(t, err)
	net.FailRenames(errors.New("cannot name it Trip"))
	_, err = e.CreateGroup(ctx, "Trip", []string{alice.ID, bogdan.ID})
	require.NoError(t, err)

	log, err := os.ReadFile(filepath.Join(dir, "engine.log"))

	require.NoError(t, err)
	require.Contains(t, string(log), "Failed to name the new group")
	for _, secret := range []string{"Alice", "Bogdan", "bogd", "Trip"} {
		require.NotContains(t, string(log), secret)
	}
}

func TestGroupAnswerWithNothingMayBeCreated(t *testing.T) {
	e, net, _ := found(t)
	net.EmptyGroupAnswer()

	_, err := e.CreateGroup(ctx, "Trip", []string{alice.ID, bogdan.ID})

	require.ErrorIs(t, err, ErrGroupMaybeCreated)
	require.Len(t, net.Groups(), 1)
	require.Empty(t, net.Renames())
	requireNoChat(t, e)
}

// A user search reaches the network each time: it is paced like a number lookup.
func TestSearchesArePaced(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	net.SetPeople(alice, bogdan)
	_, err := e.Search(ctx, "alice")
	require.NoError(t, err)
	_, err = e.Search(ctx, "alice")
	require.ErrorIs(t, err, ErrSearchLimit, "not two within the gap")
	require.Len(t, net.Searches(), 1)
	for range userSearchLimit - 1 {
		c.Advance(userSearchGap)
		_, err = e.Search(ctx, "alice")
		require.NoError(t, err)
	}
	c.Advance(userSearchGap)
	_, err = e.Search(ctx, "alice")
	require.ErrorIs(t, err, ErrSearchLimit, "not more than the limit in the window")
	c.Advance(userSearchWindow)
	_, err = e.Search(ctx, "alice")
	require.NoError(t, err)
}
