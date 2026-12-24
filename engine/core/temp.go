package core

import (
	"os"
	"path/filepath"
)

// removeTempFiles removes what the network left behind of its temporary files
// (Profile.TempFiles). Only while no bridge runs, which may be writing one.
func (e *Engine) removeTempFiles() {
	p := e.cfg.Profile
	if p == nil || p.TempFiles == "" {
		return
	}
	// The second is where they went before the app named a directory.
	for _, dir := range []string{os.TempDir(), filepath.Join(e.cfg.DataDir, "tmp")} {
		left, _ := filepath.Glob(filepath.Join(dir, p.TempFiles)) // fails only on a bad pattern
		for _, path := range left {
			if err := os.Remove(path); err != nil {
				e.log.Err(err).Msg("Failed to remove a temporary file")
			}
		}
	}
}
