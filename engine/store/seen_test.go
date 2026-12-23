package store

import (
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"
)

func TestSeenOnlyMovesForwardAndGoesWithTheChat(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1"}))
	seen, err := s.SeenMS(ctx, "c1")
	require.NoError(t, err)
	require.Zero(t, seen)
	require.NoError(t, s.SetSeenMS(ctx, "c1", 200))
	require.NoError(t, s.SetSeenMS(ctx, "c1", 100))
	seen, err = s.SeenMS(ctx, "c1")
	require.NoError(t, err)
	require.EqualValues(t, 200, seen)

	_, err = s.DeleteChat(ctx, "c1")
	require.NoError(t, err)
	seen, err = s.SeenMS(ctx, "c1")
	require.NoError(t, err)
	require.Zero(t, seen)
}

func TestUpgradeFromVersion19HasSeenNothing(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	require.NoError(t, openOld(t, path, "testdata/v19").Close())
	s := openAt(t, path)
	require.Equal(t, schema(t, open(t)), schema(t, s))
	seen, err := s.SeenMS(ctx, "c1")
	require.NoError(t, err)
	require.Zero(t, seen)
}
