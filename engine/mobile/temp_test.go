package mobile

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

func TestSetTempDirIsWhereTemporaryFilesGo(t *testing.T) {
	dir := filepath.Join(t.TempDir(), "cache")
	t.Setenv("TMPDIR", os.TempDir())
	t.Cleanup(func() { tempDirSet.Store(false) })
	require.NoError(t, SetTempDir(dir))
	assert.Equal(t, dir, os.TempDir())
	assert.DirExists(t, dir)
}
