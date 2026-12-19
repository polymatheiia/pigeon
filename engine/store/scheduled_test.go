package store

import (
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"
)

func sched(id string, at int64) Scheduled {
	return Scheduled{ID: id, Network: "messenger", ChatID: "c1", Body: "hello " + id, SendAtMS: at, CreatedMS: 1}
}

func scheduled(t *testing.T, s *Store) []Scheduled {
	t.Helper()
	got, err := s.ScheduledMessages(ctx)
	require.NoError(t, err)
	return got
}

func TestScheduledListsByTime(t *testing.T) {
	s := open(t)
	require.NoError(t, s.AddScheduled(ctx, sched("b", 200)))
	require.NoError(t, s.AddScheduled(ctx, sched("a", 100)))
	got := scheduled(t, s)
	require.Len(t, got, 2)
	require.Equal(t, "a", got[0].ID)
	require.Equal(t, StateScheduled, got[0].State)
	require.Equal(t, "hello a", got[0].Body)
	require.Error(t, s.AddScheduled(ctx, sched("a", 300)), "an ID is used once")
}

func TestDueScheduledOnlyWhenScheduledAndTimeHasCome(t *testing.T) {
	s := open(t)
	require.NoError(t, s.AddScheduled(ctx, sched("a", 100)))
	require.NoError(t, s.AddScheduled(ctx, sched("b", 200)))
	due, err := s.DueScheduled(ctx, 99)
	require.NoError(t, err)
	require.Empty(t, due)
	due, err = s.DueScheduled(ctx, 150)
	require.NoError(t, err)
	require.Len(t, due, 1)
	next, found, err := s.NextScheduledMS(ctx)
	require.NoError(t, err)
	require.True(t, found)
	require.Equal(t, int64(100), next)
	ok, err := s.ClaimScheduled(ctx, "a")
	require.NoError(t, err)
	require.True(t, ok)
	next, _, _ = s.NextScheduledMS(ctx)
	require.Equal(t, int64(200), next, "a claimed one is not waited for")
}

func TestClaimIsWonByOneCaller(t *testing.T) {
	s := open(t)
	require.NoError(t, s.AddScheduled(ctx, sched("a", 100)))
	first, err := s.ClaimScheduled(ctx, "a")
	require.NoError(t, err)
	second, err := s.ClaimScheduled(ctx, "a")
	require.NoError(t, err)
	require.True(t, first)
	require.False(t, second)
	got, _, err := s.ScheduledByID(ctx, "a")
	require.NoError(t, err)
	require.Equal(t, StateSending, got.State)
}

func TestEditMoveAndCancelOnlyBeforeASend(t *testing.T) {
	s := open(t)
	require.NoError(t, s.AddScheduled(ctx, sched("a", 100)))
	require.NoError(t, s.EditScheduled(ctx, "a", "new text"))
	require.NoError(t, s.MoveScheduled(ctx, "a", 500))
	got, _, _ := s.ScheduledByID(ctx, "a")
	require.Equal(t, "new text", got.Body)
	require.Equal(t, int64(500), got.SendAtMS)

	ok, err := s.ClaimScheduled(ctx, "a")
	require.NoError(t, err)
	require.True(t, ok)
	require.ErrorIs(t, s.EditScheduled(ctx, "a", "x"), ErrScheduledSent)
	require.ErrorIs(t, s.MoveScheduled(ctx, "a", 900), ErrScheduledSent)
	require.NoError(t, s.CancelScheduled(ctx, "a"))
	require.Empty(t, scheduled(t, s))
	require.ErrorIs(t, s.EditScheduled(ctx, "a", "x"), ErrNoScheduled)
	require.ErrorIs(t, s.CancelScheduled(ctx, "a"), ErrNoScheduled)
}

func TestMovingALateOrFailedOneSchedulesItAgain(t *testing.T) {
	s := open(t)
	for _, state := range []string{StateLate, StateFailed} {
		require.NoError(t, s.AddScheduled(ctx, sched(state, 100)))
		require.NoError(t, s.SetScheduledState(ctx, state, StateScheduled, state, "the network is stopped"))
		require.NoError(t, s.MarkScheduledNotified(ctx, state))
		require.NoError(t, s.MoveScheduled(ctx, state, 900))
		got, _, _ := s.ScheduledByID(ctx, state)
		require.Equal(t, StateScheduled, got.State)
		require.Empty(t, got.Detail)
		require.False(t, got.Notified)
	}
}

func TestSetStateChangesOnlyFromTheExpectedState(t *testing.T) {
	s := open(t)
	require.NoError(t, s.AddScheduled(ctx, sched("a", 100)))
	err := s.SetScheduledState(ctx, "a", StateSending, StateFailed, "x")
	require.ErrorIs(t, err, ErrNoScheduled, "it was not sending")
	got, _, _ := s.ScheduledByID(ctx, "a")
	require.Equal(t, StateScheduled, got.State)
}

func TestFinishRemovesTheRow(t *testing.T) {
	s := open(t)
	require.NoError(t, s.AddScheduled(ctx, sched("a", 100)))
	_, err := s.ClaimScheduled(ctx, "a")
	require.NoError(t, err)
	require.NoError(t, s.FinishScheduled(ctx, "a"))
	require.Empty(t, scheduled(t, s))
}

func TestARestartMidSendLeavesItUnknownAndNeverDue(t *testing.T) {
	path := t.TempDir() + "/um.db"
	s := openAt(t, path)
	require.NoError(t, s.AddScheduled(ctx, sched("a", 100)))
	_, err := s.ClaimScheduled(ctx, "a")
	require.NoError(t, err)
	require.NoError(t, s.DB().RawDB.Close())
	s = openAt(t, path)
	got, _, _ := s.ScheduledByID(ctx, "a")
	require.Equal(t, StateUnknown, got.State)
	due, err := s.DueScheduled(ctx, 1_000_000)
	require.NoError(t, err)
	require.Empty(t, due)
	ok, err := s.ClaimScheduled(ctx, "a")
	require.NoError(t, err)
	require.False(t, ok, "an unknown one is never claimed")
}

func TestNeedingNoticeUntilNotified(t *testing.T) {
	s := open(t)
	require.NoError(t, s.AddScheduled(ctx, sched("a", 100)))
	require.NoError(t, s.AddScheduled(ctx, sched("b", 100)))
	require.NoError(t, s.SetScheduledState(ctx, "a", StateScheduled, StateLate, "over an hour late"))
	need, err := s.NeedingNotice(ctx)
	require.NoError(t, err)
	require.Len(t, need, 1)
	require.Equal(t, "a", need[0].ID)
	require.NoError(t, s.MarkScheduledNotified(ctx, "a"))
	need, err = s.NeedingNotice(ctx)
	require.NoError(t, err)
	require.Empty(t, need)
}

func TestDeletingTheChatDropsItsScheduledMessages(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "Bob"}))
	require.NoError(t, s.AddScheduled(ctx, sched("a", 100)))
	_, err := s.DeleteChat(ctx, "c1")
	require.NoError(t, err)
	require.Empty(t, scheduled(t, s))
}

func TestScheduledTextIsNotSearchable(t *testing.T) {
	s := open(t)
	require.NoError(t, s.AddScheduled(ctx, sched("a", 100)))
	require.Empty(t, hits(t, s, "hello"))
}

func TestUpgradingFromVersion15DropsTheUnusedReplyColumnAndKeepsTheMessages(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	db := openOld(t, path, "testdata/v15")
	_, err := db.Exec(ctx, `INSERT INTO um_scheduled (id, network, chat_id, body, reply_to, send_at_ms, state, created_ms)
		VALUES ('s1', 'messenger', 'c1', 'later', 'm1', 99, 'scheduled', 5)`)
	require.NoError(t, err)
	require.NoError(t, db.Close())
	s := openAt(t, path)
	require.Equal(t, schema(t, open(t)), schema(t, s))
	m, found, err := s.ScheduledByID(ctx, "s1")
	require.NoError(t, err)
	require.True(t, found)
	require.Equal(t, "later", m.Body)
	require.Equal(t, int64(99), m.SendAtMS)
	var columns int
	require.NoError(t, s.DB().QueryRow(ctx, "SELECT COUNT(*) FROM pragma_table_info('um_scheduled') WHERE name = 'reply_to'").Scan(&columns))
	require.Zero(t, columns)
}
