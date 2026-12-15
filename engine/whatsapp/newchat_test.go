package whatsapp_test

import (
	"context"
	"errors"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/whatsmeow"

	"unifiedmessenger/engine/core"
	"unifiedmessenger/engine/fakewa"
	"unifiedmessenger/engine/whatsapp"
)

func newClock() *clock { return &clock{t: time.Now()} }

// opened is an account whose clock the test moves.
func (a *account) reopen(t *testing.T, source string, clk *clock) *account {
	t.Helper()
	again := &account{net: a.net, dir: a.dir, events: &events{}}
	e, err := core.Open(ctx, core.Config{
		DataDir: a.dir, Key: make([]byte, 32), Network: a.net, Sink: again.events.add,
		Profile: whatsapp.Profile(source), ConnectWindow: time.Millisecond, Now: clk.now,
	})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	again.e = e
	return again
}

func clocked(t *testing.T, source string, clk *clock) *account {
	t.Helper()
	a := &account{net: fakewa.New(), dir: t.TempDir(), events: &events{}}
	e, err := core.Open(ctx, core.Config{
		DataDir: a.dir, Key: make([]byte, 32), Network: a.net, Sink: a.events.add,
		Profile: whatsapp.Profile(source), ConnectWindow: time.Millisecond, Now: clk.now,
	})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	a.e = e
	require.NoError(t, a.net.AddLogin(ctx))
	return a
}

func TestBlankSearchMakesNoRequest(t *testing.T) {
	a := friend(t)
	for _, query := range []string{"", "   "} {
		people, err := a.e.Search(ctx, query)
		require.NoError(t, err)
		assert.Empty(t, people)
	}
	assert.Empty(t, a.net.LookupCalls())
}

func TestSearchFindsContactsWithoutANetworkCall(t *testing.T) {
	a := friend(t)
	people, err := a.e.Search(ctx, "bo")
	require.NoError(t, err)
	assert.Equal(t, []core.Person{{ID: "bob", Name: "Bob"}}, people)
	assert.Empty(t, a.net.LookupCalls())
}

func TestNumberSearchOffersOnePersonAndNoRequest(t *testing.T) {
	a := friend(t)
	for _, query := range []string{"+48123456789", "+48 123-456 789", " (48) 123 456 789 ", "+48.123.456.789"} {
		people, err := a.e.Search(ctx, query)
		require.NoError(t, err, query)
		assert.Equal(t, []core.Person{{ID: "+48123456789", Name: "+48123456789"}}, people, query)
	}
	assert.Empty(t, a.net.LookupCalls())
}

func TestBadNumbersOfferNobody(t *testing.T) {
	a := friend(t)
	for _, query := range []string{"12", "abc", "+1234567890123456", "123456a789", "48123456789@s.whatsapp.net", "++48123456789", "+٤٨١٢٣٤٥٦٧٨٩"} {
		people, err := a.e.Search(ctx, query)
		require.NoError(t, err, query)
		assert.Empty(t, people, query)
	}
	assert.Empty(t, a.net.LookupCalls())
}

func TestStartChatWithNumberLooksItUpOnce(t *testing.T) {
	a := friend(t)
	people, err := a.e.Search(ctx, "+48 123 456 789")
	require.NoError(t, err)
	require.Len(t, people, 1)

	chatID, err := a.e.StartChat(ctx, people[0].ID)
	require.NoError(t, err)
	assert.Equal(t, []string{"+48123456789"}, a.net.LookupCalls())
	chats, err := a.e.Chats(ctx)
	require.NoError(t, err)
	require.Len(t, chats, 1)
	assert.Equal(t, chatID, chats[0].ID)
	assert.False(t, chats[0].Request, "the owner started it")

	again, err := a.e.StartChat(ctx, people[0].ID)
	require.NoError(t, err)
	assert.Equal(t, chatID, again)
	assert.Len(t, a.net.LookupCalls(), 1, "no second lookup")

	// The owner may write at once.
	_, err = a.e.Send(ctx, chatID, "hello")
	require.NoError(t, err)
	assert.Equal(t, []string{"hello"}, a.net.Sent())
}

func TestStartChatNeedsASearchFirst(t *testing.T) {
	a := friend(t)
	_, err := a.e.StartChat(ctx, "+48123456789")
	require.ErrorIs(t, err, core.ErrUnknownPerson)
	assert.Empty(t, a.net.LookupCalls())
}

func TestNotOnWhatsAppLeavesNoChat(t *testing.T) {
	a := friend(t)
	a.net.ResolveFails(errors.New("the server said +48123456789 is not on WhatsApp"))
	people, err := a.e.Search(ctx, "+48123456789")
	require.NoError(t, err)
	require.Len(t, people, 1)

	_, err = a.e.StartChat(ctx, people[0].ID)
	require.Error(t, err)
	chats, err := a.e.Chats(ctx)
	require.NoError(t, err)
	assert.Empty(t, chats)
	assert.Len(t, a.net.LookupCalls(), 1, "no second try by itself")
}

func TestLookupLimits(t *testing.T) {
	clk := newClock()
	a := clocked(t, "whatsapp1", clk)
	a.net.ResolveFails(errors.New("not on WhatsApp"))
	start := func(n int) error {
		number := "+4812345678" + string(rune('0'+n))
		people, err := a.e.Search(ctx, number)
		require.NoError(t, err)
		require.Len(t, people, 1)
		_, err = a.e.StartChat(ctx, people[0].ID)
		return err
	}

	require.Error(t, start(0))
	require.Len(t, a.net.LookupCalls(), 1)
	// Within ten seconds.
	clk.advance(5 * time.Second)
	require.ErrorIs(t, start(1), core.ErrLookupLimit)
	assert.Len(t, a.net.LookupCalls(), 1)

	for i := 1; i < 5; i++ {
		clk.advance(11 * time.Second)
		err := start(i)
		require.NotErrorIs(t, err, core.ErrLookupLimit)
		require.Error(t, err)
	}
	require.Len(t, a.net.LookupCalls(), 5)

	// The sixth in the hour.
	clk.advance(11 * time.Second)
	require.ErrorIs(t, start(5), core.ErrLookupLimit)
	assert.Len(t, a.net.LookupCalls(), 5)

	// A restart keeps the count.
	a.e.Close()
	again := a.reopen(t, "whatsapp1", clk)
	people, err := again.e.Search(ctx, "+48123456786")
	require.NoError(t, err)
	require.Len(t, people, 1)
	_, err = again.e.StartChat(ctx, people[0].ID)
	require.ErrorIs(t, err, core.ErrLookupLimit)
	assert.Len(t, a.net.LookupCalls(), 5)

	// An hour after the first, there is room again.
	clk.advance(time.Hour)
	_, err = again.e.StartChat(ctx, people[0].ID)
	require.Error(t, err)
	require.NotErrorIs(t, err, core.ErrLookupLimit)
	assert.Len(t, a.net.LookupCalls(), 6)
}

func TestStartChatWithAContactNeedsNoLookupSlot(t *testing.T) {
	clk := newClock()
	a := clocked(t, "whatsapp1", clk)
	a.net.AddContact("bob", "Bob")
	a.net.AddContact("amy", "Amy")
	for _, name := range []string{"bob", "amy"} {
		people, err := a.e.Search(ctx, name)
		require.NoError(t, err)
		require.Len(t, people, 1)
		// Back to back: the contacts are not paced as numbers are.
		_, err = a.e.StartChat(ctx, people[0].ID)
		require.NoError(t, err, name)
	}
}

func TestStartChatTwiceGivesOneChat(t *testing.T) {
	a := friend(t)
	people, err := a.e.Search(ctx, "bob")
	require.NoError(t, err)
	require.Len(t, people, 1)
	first, err := a.e.StartChat(ctx, people[0].ID)
	require.NoError(t, err)
	second, err := a.e.StartChat(ctx, people[0].ID)
	require.NoError(t, err)
	assert.Equal(t, first, second)
	chats, err := a.e.Chats(ctx)
	require.NoError(t, err)
	assert.Len(t, chats, 1)
}

// people searches for each contact and returns the people found.
func (a *account) contacts(t *testing.T, names ...string) []string {
	t.Helper()
	var ids []string
	for _, name := range names {
		a.net.AddContact(name, name)
		found, err := a.e.Search(ctx, name)
		require.NoError(t, err)
		require.Len(t, found, 1)
		ids = append(ids, found[0].ID)
	}
	return ids
}

func TestGroupNeedsNameAndTwoPeople(t *testing.T) {
	a := friend(t)
	ids := a.contacts(t, "amy", "cat")
	for _, tc := range []struct {
		name string
		ids  []string
	}{{"", ids}, {"  ", ids}, {"Team", ids[:1]}, {"Team", []string{ids[0], ids[0]}}} {
		_, err := a.e.CreateGroup(ctx, tc.name, tc.ids)
		require.ErrorIs(t, err, core.ErrGroupNeeds)
	}
	assert.Empty(t, a.net.GroupsCreated())
}

func TestGroupIsCreatedOnceAndNotRenamed(t *testing.T) {
	a := friend(t)
	ids := a.contacts(t, "amy", "cat")
	chatID, err := a.e.CreateGroup(ctx, "Team", ids)
	require.NoError(t, err)

	assert.Equal(t, []string{"Team"}, a.net.GroupsCreated())
	assert.Empty(t, a.net.Renames(), "the connector names the group when it creates it")
	chats, err := a.e.Chats(ctx)
	require.NoError(t, err)
	require.Len(t, chats, 1)
	assert.Equal(t, chatID, chats[0].ID)
	assert.True(t, chats[0].IsGroup)
	assert.False(t, chats[0].Request)
}

func TestGroupMaybeCreatedAfterAmbiguousFailure(t *testing.T) {
	a := friend(t)
	ids := a.contacts(t, "amy", "cat")

	a.net.FailGroupCreate(context.DeadlineExceeded)
	_, err := a.e.CreateGroup(ctx, "Team", ids)
	require.ErrorIs(t, err, core.ErrGroupMaybeCreated)

	a.net.FailGroupCreate(whatsmeow.ErrNotConnected)
	_, err = a.e.CreateGroup(ctx, "Team", ids)
	require.Error(t, err)
	assert.NotErrorIs(t, err, core.ErrGroupMaybeCreated, "it never left")

	a.net.FailGroupCreate(whatsmeow.ErrClientIsNil)
	_, err = a.e.CreateGroup(ctx, "Team", ids)
	require.Error(t, err)
	assert.NotErrorIs(t, err, core.ErrGroupMaybeCreated)
	assert.Len(t, a.net.GroupsCreated(), 3, "never retried by itself")
}

func TestSendingFromTheRightAccount(t *testing.T) {
	one, two := newAccount(t, "whatsapp1"), newAccount(t, "whatsapp2")
	for _, a := range []*account{one, two} {
		a.net.AddContact("bob", "Bob")
	}
	chats := map[*account]string{}
	for _, a := range []*account{one, two} {
		people, err := a.e.Search(ctx, "bob")
		require.NoError(t, err)
		require.Len(t, people, 1)
		chats[a], err = a.e.StartChat(ctx, people[0].ID)
		require.NoError(t, err)
	}
	_, err := one.e.Send(ctx, chats[one], "from one")
	require.NoError(t, err)
	_, err = two.e.Send(ctx, chats[two], "from two")
	require.NoError(t, err)

	assert.Equal(t, []string{"from one"}, one.net.Sent())
	assert.Equal(t, []string{"from two"}, two.net.Sent())
}
