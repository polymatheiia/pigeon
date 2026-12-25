package mobile

import (
	"fmt"
	"os"
	"sync/atomic"
)

var tempDirSet atomic.Bool

// SetTempDir names the directory of the whole process for temporary files, the
// app's cache directory: Android has none that every app may write to. Call it
// once, before any engine is opened.
func SetTempDir(dir string) error {
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return fmt.Errorf("create the temporary directory: %w", err)
	}
	if err := os.Setenv("TMPDIR", dir); err != nil {
		return fmt.Errorf("set the temporary directory: %w", err)
	}
	tempDirSet.Store(true)
	return nil
}
