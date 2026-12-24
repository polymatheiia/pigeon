package mobile

import (
	"context"
	"encoding/json"
	"errors"

	"pigeon/engine/backup"
)

// BackupFolder is the folder the owner chose, as the app serves it. Files cross
// as local paths. Put is complete or leaves no file under the name.
type BackupFolder interface {
	// List returns the file names, one per line.
	List() (string, error)
	Get(name, dst string) error
	Put(name, src string) error
	Delete(name string) error
}

// The starts of the messages of the errors the app tells apart.
const (
	BackupWrongPassphrase = "wrong passphrase"
	BackupWeakPassphrase  = "weak passphrase"
	BackupNeedsConfirm    = "the store has chats: confirm to merge the backup into them"
	BackupNotFolder       = "folder is not a backup folder"
	BackupNoBackup        = "folder has no backup"
)

// backupContext returns the context of a Run or a Restore, which BackupCancel ends, and what to call when
// the call is over.
func (s *Session) backupContext() (context.Context, func()) {
	ctx, cancel := context.WithCancel(context.Background())
	s.backupMu.Lock()
	s.backupCancel = cancel
	s.backupMu.Unlock()
	return ctx, func() {
		s.backupMu.Lock()
		s.backupCancel = nil
		s.backupMu.Unlock()
		cancel()
	}
}

// BackupCancel stops the BackupRun, BackupRestore or BackupRestoreWithKey that is running, between two
// pieces: the app calls it when it is told to stop. It does nothing when none runs. The stopped call
// returns an error that says the context was canceled, and the next run carries on from the same state.
func (s *Session) BackupCancel() {
	s.backupMu.Lock()
	defer s.backupMu.Unlock()
	if s.backupCancel != nil {
		s.backupCancel()
	}
}

// The passphrase crosses as a Go string, which cannot be wiped from memory; that is
// accepted by design (the key it makes is what the app keeps).
//
// BackupSetup makes the folder a backup folder, or checks the passphrase
// against one that is, and returns the key to keep protected. It never logs or
// stores the passphrase or the key.
func (s *Session) BackupSetup(folder BackupFolder, passphrase string) (key []byte, err error) {
	err = s.engine.BackupExclusive(func() error {
		if err := s.engine.BackupStore().EnableTombstones(context.Background()); err != nil {
			return err
		}
		key, err = backup.Setup(folder, passphrase, s.engine.BackupTempDir())
		return err
	})
	return key, err
}

// SetBackupDisappearing says whether the next runs keep the messages that disappear, until their time. They are left
// out unless it is called with true.
func (s *Session) SetBackupDisappearing(keep bool) { s.backupTimed.Store(keep) }

// BackupRun brings the backup up to date. extra is a JSON object of the app's
// own data by key, as strings. scope names this engine among those that share
// the folder. It returns the result as JSON.
func (s *Session) BackupRun(folder BackupFolder, key []byte, extra, scope string) (out string, err error) {
	var data map[string]string
	if extra != "" {
		if err := json.Unmarshal([]byte(extra), &data); err != nil {
			return "", errors.New("extra is not a JSON object of strings")
		}
	}
	ctx, done := s.backupContext()
	defer done()
	err = s.engine.BackupExclusive(func() error {
		if err := s.engine.BackupStore().EnableTombstones(ctx); err != nil {
			return err
		}
		if err := s.engine.BackupStore().TakeTimers(ctx); err != nil {
			return err
		}
		run := backup.Run
		if s.backupTimed.Load() {
			run = backup.RunWithTimed
		}
		out, err = toJSON(run(ctx, s.engine.BackupStore(), folder, key, data, s.engine.BackupTempDir(), scope))
		return err
	})
	return out, err
}

// BackupRestore adds the backup's chats, messages, files and links to what the
// phone has. With chats already there it needs confirm. It touches no login and
// sends nothing. The result is JSON with counts and the app's own data.
func (s *Session) BackupRestore(folder BackupFolder, passphrase, scope string, confirm bool) (out string, err error) {
	ctx, done := s.backupContext()
	defer done()
	err = s.engine.BackupExclusive(func() error {
		if err := s.engine.BackupStore().EnableTombstones(ctx); err != nil {
			return err
		}
		out, err = toJSON(backup.Restore(ctx, s.engine.BackupStore(), folder, passphrase, s.engine.BackupMediaDir(), s.engine.BackupTempDir(), scope, confirm))
		return err
	})
	return out, err
}

// BackupRestoreWithKey is BackupRestore with the key BackupSetup returned in place of the passphrase: for an
// account whose engine is made after the owner restored, so that its own scope is restored then.
func (s *Session) BackupRestoreWithKey(folder BackupFolder, key []byte, scope string, confirm bool) (out string, err error) {
	ctx, done := s.backupContext()
	defer done()
	err = s.engine.BackupExclusive(func() error {
		if err := s.engine.BackupStore().EnableTombstones(ctx); err != nil {
			return err
		}
		out, err = toJSON(backup.RestoreWithKey(ctx, s.engine.BackupStore(), folder, key, s.engine.BackupMediaDir(), s.engine.BackupTempDir(), scope, confirm))
		return err
	})
	return out, err
}
