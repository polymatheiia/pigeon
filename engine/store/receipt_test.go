package store

import (
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"
)

func TestAReceiptOwedIsKeptAcrossARestart(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	s := openAt(t, path)
	owed, err := s.ReceiptOwed(ctx, "c1")
	require.NoError(t, err)
	require.False(t, owed)
	require.NoError(t, s.SetReceiptOwed(ctx, "c1", true))
	require.NoError(t, s.SetReceiptOwed(ctx, "c1", true), "twice is once")
	require.NoError(t, s.SetReceiptOwed(ctx, "c2", true))
	require.NoError(t, s.SetReceiptOwed(ctx, "c2", false))

	again := openAt(t, path)
	owed, err = again.ReceiptOwed(ctx, "c1")
	require.NoError(t, err)
	require.True(t, owed)
	owed, err = again.ReceiptOwed(ctx, "c2")
	require.NoError(t, err)
	require.False(t, owed)
}

func TestUpgradeFromVersion17HasNoReceiptsOwed(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	require.NoError(t, openOld(t, path, "testdata/v17").Close())
	s := openAt(t, path)
	require.Equal(t, schema(t, open(t)), schema(t, s))
	owed, err := s.ReceiptOwed(ctx, "c1")
	require.NoError(t, err)
	require.False(t, owed)
}
