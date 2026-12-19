package localmatrix

import (
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"
)

// The path of a file is left out of an error, and an error that has none is kept whole.
func TestWithoutPathKeepsWhatItCannotStrip(t *testing.T) {
	_, err := os.Stat(filepath.Join(t.TempDir(), "secret-name"))
	require.NotContains(t, withoutPath(err).Error(), "secret-name")
	require.ErrorIs(t, withoutPath(err), fs.ErrNotExist)
	plain := errors.New("plain")
	require.Equal(t, plain, withoutPath(plain))
	require.NotContains(t, fmt.Errorf("read: %w", withoutPath(plain)).Error(), "%!w")
}
