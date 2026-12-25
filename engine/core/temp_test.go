package core

import (
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"pigeon/engine/fakewa"
)

// A process that dies while it reads the history leaves the file behind, which
// nothing else would ever remove.
func TestAProfilesTemporaryFilesGoAtOpenAndAtLogOut(t *testing.T) {
	data, shared := t.TempDir(), t.TempDir()
	t.Setenv("TMPDIR", shared)
	left := []string{filepath.Join(shared, "archive-1"), filepath.Join(data, "tmp", "archive-2")}
	other := filepath.Join(shared, "unrelated")
	leave := func() {
		require.NoError(t, os.MkdirAll(filepath.Join(data, "tmp"), 0o700))
		for _, path := range append(left, other) {
			require.NoError(t, os.WriteFile(path, []byte("x"), 0o600))
		}
	}
	gone := func() {
		for _, path := range left {
			assert.NoFileExists(t, path)
		}
		assert.FileExists(t, other)
		// It may be where the next one goes.
		assert.DirExists(t, filepath.Join(data, "tmp"))
	}

	leave()
	e, err := Open(ctx, Config{
		DataDir: data, Key: make([]byte, 32), Network: fakewa.New(), ConnectWindow: time.Millisecond,
		Profile: &Profile{Source: "signal", SharedProcess: true, TempFiles: "archive-*"},
	})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	gone()

	leave()
	_, err = e.LogOut(ctx, logOutConfirmation)
	require.NoError(t, err)
	gone()
}
