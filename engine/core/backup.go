package core

import (
	"path/filepath"

	"unifiedmessenger/engine/store"
)

// BackupStore is the store the backup reads and the restore fills.
func (e *Engine) BackupStore() *store.Store { return e.st }

// BackupMediaDir is where restored files go: the cache, so that its limit applies to them.
func (e *Engine) BackupMediaDir() string { return filepath.Join(e.cfg.DataDir, mediaDir) }

// BackupTempDir is where a backup or restore stages files. It is inside the
// data directory, which only the app can read.
func (e *Engine) BackupTempDir() string { return filepath.Join(e.cfg.DataDir, "backup-tmp") }

// BackupExclusive runs fn with no other backup setup, run or restore in progress
// on this engine: a run and a "Back up now" at once would each forget the
// deletes noted since the other began.
func (e *Engine) BackupExclusive(fn func() error) error {
	e.backupMu.Lock()
	defer e.backupMu.Unlock()
	return fn()
}
