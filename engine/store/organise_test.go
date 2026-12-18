package store

import (
	"testing"

	"github.com/stretchr/testify/require"
)

var (
	anna    = ChatRef{"telegram", "t1"}
	annaWA  = ChatRef{"whatsapp", "w1"}
	annaMsg = ChatRef{NetworkMessenger, "m1"}
	team    = ChatRef{"telegram", "g1"}
)

// linked makes the chats one person's and returns the person.
func linked(t *testing.T, s *Store, chats ...ChatRef) int64 {
	t.Helper()
	var first int64
	for i, c := range chats {
		id, err := s.LinkChat(ctx, c.Network, c.ChatID, false)
		require.NoError(t, err)
		if i == 0 {
			first = id
		} else {
			require.NoError(t, s.MergePersons(ctx, first, id))
		}
	}
	return first
}

func state(t *testing.T, s *Store) Organise {
	t.Helper()
	o, err := s.Organise(ctx)
	require.NoError(t, err)
	return o
}

func TestPinAndUnpin(t *testing.T) {
	s := open(t)
	require.NoError(t, s.Pin(ctx, anna, true))
	require.NoError(t, s.Pin(ctx, anna, true), "pinning twice is fine")
	require.Equal(t, []ChatRef{anna}, state(t, s).Pinned)
	require.NoError(t, s.Pin(ctx, anna, false))
	require.Empty(t, state(t, s).Pinned)
}

func TestPinAPersonPinsEveryNetworkOfThem(t *testing.T) {
	s := open(t)
	linked(t, s, anna, annaWA)
	require.NoError(t, s.Pin(ctx, annaWA, true))
	require.ElementsMatch(t, []ChatRef{anna, annaWA}, state(t, s).Pinned)
	require.NoError(t, s.Pin(ctx, anna, false))
	require.Empty(t, state(t, s).Pinned)
}

func TestPinAGroupIsOneChat(t *testing.T) {
	s := open(t)
	_, err := s.LinkChat(ctx, team.Network, team.ChatID, true)
	require.NoError(t, err)
	require.NoError(t, s.Pin(ctx, team, true))
	require.Equal(t, []ChatRef{team}, state(t, s).Pinned)
}

func TestLinkingKeepsAPinOnTheWholePerson(t *testing.T) {
	s := open(t)
	a, err := s.LinkChat(ctx, anna.Network, anna.ChatID, false)
	require.NoError(t, err)
	b, err := s.LinkChat(ctx, annaWA.Network, annaWA.ChatID, false)
	require.NoError(t, err)
	require.NoError(t, s.Pin(ctx, anna, true))
	require.NoError(t, s.MergePersons(ctx, a, b))
	require.ElementsMatch(t, []ChatRef{anna, annaWA}, state(t, s).Pinned)
}

func TestSplitKeepsEachChatsPinAndSnooze(t *testing.T) {
	s := open(t)
	linked(t, s, anna, annaWA)
	require.NoError(t, s.Pin(ctx, anna, true))
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	_, err := s.SplitChat(ctx, annaWA.Network, annaWA.ChatID)
	require.NoError(t, err)
	require.ElementsMatch(t, []ChatRef{anna, annaWA}, state(t, s).Pinned)
	require.Len(t, state(t, s).Snoozed, 2)
	require.NoError(t, s.Pin(ctx, annaWA, false))
	require.Equal(t, []ChatRef{anna}, state(t, s).Pinned, "now they are two people")
}

func TestSnoozeCoversAllNetworksAndUnsnoozeClearsThem(t *testing.T) {
	s := open(t)
	linked(t, s, anna, annaWA, annaMsg)
	require.NoError(t, s.Snooze(ctx, annaWA, 5000))
	got := state(t, s).Snoozed
	require.Len(t, got, 3)
	for _, sn := range got {
		require.Equal(t, int64(5000), sn.UntilMS)
		require.False(t, sn.Woken)
	}
	require.NoError(t, s.Unsnooze(ctx, anna))
	require.Empty(t, state(t, s).Snoozed)
}

func TestSnoozeAgainMovesTheTime(t *testing.T) {
	s := open(t)
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	require.NoError(t, s.Snooze(ctx, anna, 9000))
	got := state(t, s).Snoozed
	require.Len(t, got, 1)
	require.Equal(t, int64(9000), got[0].UntilMS)
}

func TestWakeDueRemindsOnceEvenWithNothingNew(t *testing.T) {
	s := open(t)
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	require.NoError(t, s.Snooze(ctx, team, 8000))
	due, err := s.WakeDue(ctx, 4999)
	require.NoError(t, err)
	require.Empty(t, due)
	due, err = s.WakeDue(ctx, 5000)
	require.NoError(t, err)
	require.Equal(t, []ChatRef{anna}, due)
	got := state(t, s).Snoozed
	require.Len(t, got, 2)
	require.True(t, got[0].Woken, "it stays, woken, until the owner opens it")
	// until the reminder is shown it is asked for again: a crash must not lose it
	due, err = s.WakeDue(ctx, 5001)
	require.NoError(t, err)
	require.Equal(t, []ChatRef{anna}, due)
	require.NoError(t, s.MarkReminded(ctx, anna))
	due, err = s.WakeDue(ctx, 6000)
	require.NoError(t, err)
	require.Empty(t, due)
	due, err = s.WakeDue(ctx, 9000)
	require.NoError(t, err)
	require.Equal(t, []ChatRef{team}, due)
}

func TestOnePersonOnNetworksRemindsOnce(t *testing.T) {
	s := open(t)
	linked(t, s, anna, annaWA)
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	due, err := s.WakeDue(ctx, 6000)
	require.NoError(t, err)
	require.Len(t, due, 1)
	require.NoError(t, s.MarkReminded(ctx, due[0]))
	due, err = s.WakeDue(ctx, 7000)
	require.NoError(t, err)
	require.Empty(t, due)
}

func TestWakeAfterARestartStillReminds(t *testing.T) {
	path := t.TempDir() + "/um.db"
	s := openAt(t, path)
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	require.NoError(t, s.DB().RawDB.Close())
	s = openAt(t, path)
	due, err := s.WakeDue(ctx, 1_000_000)
	require.NoError(t, err)
	require.Equal(t, []ChatRef{anna}, due, "the phone was off when it was due")
}

func TestNextSnoozeDue(t *testing.T) {
	s := open(t)
	_, found, err := s.NextSnoozeMS(ctx)
	require.NoError(t, err)
	require.False(t, found)
	require.NoError(t, s.Snooze(ctx, anna, 9000))
	require.NoError(t, s.Snooze(ctx, team, 5000))
	next, found, err := s.NextSnoozeMS(ctx)
	require.NoError(t, err)
	require.True(t, found)
	require.Equal(t, int64(5000), next)
	_, err = s.WakeDue(ctx, 5000)
	require.NoError(t, err)
	next, _, err = s.NextSnoozeMS(ctx)
	require.NoError(t, err)
	require.Equal(t, int64(9000), next, "a woken one is not waited for")
}

func TestDeletingAChatForgetsItsPinAndSnooze(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "m1", Name: "Anna"}))
	require.NoError(t, s.Pin(ctx, annaMsg, true))
	require.NoError(t, s.Snooze(ctx, annaMsg, 5000))
	_, err := s.DeleteChat(ctx, "m1")
	require.NoError(t, err)
	require.Empty(t, state(t, s).Pinned)
	require.Empty(t, state(t, s).Snoozed)
}

func TestUnlinkingDropsTheChatsOrganisingOnlyWithTheChat(t *testing.T) {
	s := open(t)
	linked(t, s, anna, annaWA)
	require.NoError(t, s.Pin(ctx, anna, true))
	require.NoError(t, s.UnlinkChat(ctx, annaWA.Network, annaWA.ChatID))
	require.ElementsMatch(t, []ChatRef{anna, annaWA}, state(t, s).Pinned, "unlinking is not deleting")
}

func TestSnoozingAgainAfterTheReminderRemindsAgain(t *testing.T) {
	s := open(t)
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	_, err := s.WakeDue(ctx, 5000)
	require.NoError(t, err)
	require.NoError(t, s.MarkReminded(ctx, anna))
	require.NoError(t, s.Snooze(ctx, anna, 8000))
	due, err := s.WakeDue(ctx, 6000)
	require.NoError(t, err)
	require.Empty(t, due, "snoozed again, not woken")
	due, err = s.WakeDue(ctx, 8000)
	require.NoError(t, err)
	require.Equal(t, []ChatRef{anna}, due)
}
