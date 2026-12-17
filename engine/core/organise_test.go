package core

import (
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/require"

	"unifiedmessenger/engine/fakenet"
	"unifiedmessenger/engine/localmatrix"
	"unifiedmessenger/engine/store"
)

// clock is a time the test moves.
type clock struct {
	mu sync.Mutex
	t  time.Time
}

func newClock() *clock { return &clock{t: time.UnixMilli(1_000_000)} }

func (c *clock) Now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.t
}

func (c *clock) Advance(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.t = c.t.Add(d)
}

func (c *clock) MS() int64 { return c.Now().UnixMilli() }

func openClock(t *testing.T, dir string, net *fakenet.Network, c *clock, s *sink) *Engine {
	t.Helper()
	cfg := Config{DataDir: dir, Key: make([]byte, 32), Network: net, ConnectWindow: time.Millisecond, Now: c.Now}
	if s != nil {
		cfg.Sink = s.add
	}
	e, err := Open(ctx, cfg)
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	return e
}

func loggedInClock(t *testing.T) (*Engine, *fakenet.Network, string, *clock, *sink) {
	t.Helper()
	dir, net, c, s := t.TempDir(), fakenet.New(), newClock(), &sink{}
	e := openClock(t, dir, net, c, s)
	require.NoError(t, net.AddLogin(ctx))
	return e, net, dir, c, s
}

func mref(chatID string) store.ChatRef {
	return store.ChatRef{Network: store.NetworkMessenger, ChatID: chatID}
}

func TestSearchAllFindsDeliveredTextAndNamesTheChat(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "Mój żółw śpi")
	net.Deliver("c1", "m2", "bob", "see you at six")
	chat := onlyChat(t, e)
	hits, err := e.SearchAll(ctx, "zolw")
	require.NoError(t, err)
	require.Len(t, hits, 1)
	require.Equal(t, chat.ID, hits[0].ChatID)
	require.Equal(t, "Mój żółw śpi", hits[0].Text)
	require.Equal(t, "message", hits[0].Kind)
}

func TestSearchAllWorksWhileHalted(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "needle")
	e.halt("test")
	hits, err := e.SearchAll(ctx, "needle")
	require.NoError(t, err)
	require.Len(t, hits, 1)
}

func TestPinAndSnoozeAreKeptAndAnnounced(t *testing.T) {
	e, _, _, c, s := loggedInClock(t)
	require.NoError(t, e.Pin(ctx, mref("c1"), true))
	require.NoError(t, e.Snooze(ctx, mref("c2"), c.MS()+60_000))
	state, err := e.OrganiseState(ctx)
	require.NoError(t, err)
	require.Equal(t, []store.ChatRef{mref("c1")}, state.Pinned)
	require.Len(t, state.Snoozed, 1)
	require.True(t, s.has(localmatrix.Event{Type: "organise", ChatID: "c1"}))
	require.NoError(t, e.Pin(ctx, mref("c1"), false))
	require.NoError(t, e.Unsnooze(ctx, mref("c2")))
	state, err = e.OrganiseState(ctx)
	require.NoError(t, err)
	require.Empty(t, state.Pinned)
	require.Empty(t, state.Snoozed)
}

func TestSnoozeInThePastIsRefused(t *testing.T) {
	e, _, _, c, _ := loggedInClock(t)
	require.ErrorIs(t, e.Snooze(ctx, mref("c1"), c.MS()), ErrPast)
	require.ErrorIs(t, e.Snooze(ctx, mref("c1"), c.MS()-1), ErrPast)
}

func TestReminderComesOnceAtTheTime(t *testing.T) {
	e, _, _, c, s := loggedInClock(t)
	require.NoError(t, e.Snooze(ctx, mref("c1"), c.MS()+60_000))
	due, err := e.DueReminders(ctx)
	require.NoError(t, err)
	require.Empty(t, due)
	c.Advance(time.Minute)
	due, err = e.DueReminders(ctx)
	require.NoError(t, err)
	require.Equal(t, []store.ChatRef{mref("c1")}, due)
	require.True(t, s.has(localmatrix.Event{Type: "organise"}), "the row moves back to the top")
	require.NoError(t, e.Reminded(ctx, mref("c1")))
	due, err = e.DueReminders(ctx)
	require.NoError(t, err)
	require.Empty(t, due)
}

func TestReminderAfterARestartComesWhenThePhoneIsBack(t *testing.T) {
	e, net, dir, c, _ := loggedInClock(t)
	require.NoError(t, e.Snooze(ctx, mref("c1"), c.MS()+60_000))
	e.Close()
	c.Advance(3 * time.Hour)
	e = openClock(t, dir, net, c, nil)
	due, err := e.DueReminders(ctx)
	require.NoError(t, err)
	require.Equal(t, []store.ChatRef{mref("c1")}, due)
}

func TestOpeningAWokenChatEndsItWithoutAnotherReminder(t *testing.T) {
	e, _, _, c, _ := loggedInClock(t)
	require.NoError(t, e.Snooze(ctx, mref("c1"), c.MS()+1000))
	c.Advance(time.Minute)
	_, err := e.DueReminders(ctx)
	require.NoError(t, err)
	require.NoError(t, e.Unsnooze(ctx, mref("c1")))
	c.Advance(time.Hour)
	due, err := e.DueReminders(ctx)
	require.NoError(t, err)
	require.Empty(t, due)
}

func TestNextDueIsTheEarlierOfSnoozeAndSchedule(t *testing.T) {
	e, _, _, c, _ := loggedInClock(t)
	_, found, err := e.NextDueMS(ctx)
	require.NoError(t, err)
	require.False(t, found)
	require.NoError(t, e.Snooze(ctx, mref("c1"), c.MS()+90_000))
	next, found, err := e.NextDueMS(ctx)
	require.NoError(t, err)
	require.True(t, found)
	require.Equal(t, c.MS()+90_000, next)
}
