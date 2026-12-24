//go:build signal

package mobile

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// With no login nothing is sent anywhere: this only opens the store.
func TestOpenSignalLeavesTheTemporaryDirectoryThatWasSet(t *testing.T) {
	cache, before := t.TempDir(), t.TempDir()
	t.Setenv("TMPDIR", before)
	t.Cleanup(func() { tempDirSet.Store(false) })
	key := make([]byte, 32)
	open := func(data string) {
		session, err := OpenSignal(data, key, key, Signal, nil)
		require.NoError(t, err)
		session.Close()
	}

	// An app that never names one gets one in Signal's data, as before.
	data := t.TempDir()
	open(data)
	assert.Equal(t, filepath.Join(data, "tmp"), os.TempDir())

	require.NoError(t, SetTempDir(cache))
	open(t.TempDir())
	assert.Equal(t, cache, os.TempDir())
}
