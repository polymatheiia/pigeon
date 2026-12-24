package store

import (
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"
)

func TestExpiredListsOnlyWhatRanOut(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1"}))
	for _, id := range []string{"past", "future", "waiting", "plain"} {
		_, err := s.DB().Exec(ctx, `INSERT INTO um_message (id, chat_id, sender_id, sender_name, body, status, timestamp_ms, from_me)
			VALUES ($1, 'c1', 'x', 'X', 'b', '', 1, false)`, id)
		require.NoError(t, err)
	}
	require.NoError(t, s.SetTimed(ctx, "past", 100))
	require.NoError(t, s.SetTimed(ctx, "future", 300))
	require.NoError(t, s.SetTimed(ctx, "waiting", 0))
	gone, err := s.Expired(ctx, 200)
	require.NoError(t, err)
	require.Len(t, gone, 1)
	require.Equal(t, "past", gone[0].ID)
	require.Equal(t, "c1", gone[0].ChatID)

	_, err = s.DeleteMessage(ctx, "past")
	require.NoError(t, err)
	var left int
	require.NoError(t, s.DB().QueryRow(ctx, "SELECT COUNT(*) FROM um_timed").Scan(&left))
	require.Equal(t, 2, left, "the mark goes with the message")
}

func TestUpgradeFromVersion20HasNoTimedMessages(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	require.NoError(t, openOld(t, path, "testdata/v20").Close())
	s := openAt(t, path)
	require.Equal(t, schema(t, open(t)), schema(t, s))
}
