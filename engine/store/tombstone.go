package store

import (
	"context"

	"go.mau.fi/util/dbutil"
)

// Tombstone notes that the owner deleted a message ("msg"), a chat ("chat") or a
// person link ("link"). A backup removes content only for these notes: absence
// from the store is never a reason.
type Tombstone struct {
	Kind, ID, ChatID string
	TS               int64
}

// EnableTombstones makes the store note every message, chat and person link it
// deletes, from now on. Nothing is noted before the first call, because nobody
// reads the notes before a backup is set up. It is safe to call on every start.
func (s *Store) EnableTombstones(ctx context.Context) error {
	for _, q := range []string{
		`CREATE TRIGGER IF NOT EXISTS um_backup_msg_deleted AFTER DELETE ON um_message
			BEGIN INSERT INTO um_backup_tomb (kind, id, chat_id, ts) VALUES ('msg', old.id, old.chat_id, old.timestamp_ms); END`,
		`CREATE TRIGGER IF NOT EXISTS um_backup_link_deleted AFTER DELETE ON um_person_chat
			BEGIN INSERT INTO um_backup_tomb (kind, id, chat_id, ts) VALUES ('link', old.network || char(0) || old.chat_id, old.chat_id, 0); END`,
		`CREATE TRIGGER IF NOT EXISTS um_backup_chat_deleted AFTER DELETE ON um_chat
			BEGIN INSERT INTO um_backup_tomb (kind, id, chat_id, ts) VALUES ('chat', old.id, old.id, 0); END`,
	} {
		if _, err := s.db.Exec(ctx, q); err != nil {
			return err
		}
	}
	return nil
}

// Tombstones returns the notes, oldest first.
func (s *Store) Tombstones(ctx context.Context) ([]Tombstone, error) {
	rows, err := s.db.Query(ctx, "SELECT kind, id, chat_id, ts FROM um_backup_tomb ORDER BY rowid")
	return dbutil.NewRowIterWithError(rows, func(r dbutil.Scannable) (t Tombstone, err error) {
		err = r.Scan(&t.Kind, &t.ID, &t.ChatID, &t.TS)
		return
	}, err).AsList()
}

// ClearTombstones forgets the oldest n notes: the ones a backup has taken into
// account. Newer ones stay.
func (s *Store) ClearTombstones(ctx context.Context, n int) error {
	_, err := s.db.Exec(ctx, "DELETE FROM um_backup_tomb WHERE rowid IN (SELECT rowid FROM um_backup_tomb ORDER BY rowid LIMIT $1)", n)
	return err
}

// BackupState returns the digest of each piece this install last wrote to the
// backup folder, by the piece's name. It lets a run skip pieces that did not change.
func (s *Store) BackupState(ctx context.Context, folderID string) (map[string]string, error) {
	rows, err := s.db.Query(ctx, "SELECT logical, digest FROM um_backup_state WHERE folder_id = $1", folderID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	out := map[string]string{}
	for rows.Next() {
		var l, d string
		if err = rows.Scan(&l, &d); err != nil {
			return nil, err
		}
		out[l] = d
	}
	return out, rows.Err()
}

// SetBackupState records the digests of the pieces just written, in one write.
func (s *Store) SetBackupState(ctx context.Context, folderID string, digests map[string]string) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		for l, d := range digests {
			_, err := s.db.Exec(ctx, `INSERT INTO um_backup_state (folder_id, logical, digest) VALUES ($1, $2, $3)
				ON CONFLICT (folder_id, logical) DO UPDATE SET digest = excluded.digest`, folderID, l, d)
			if err != nil {
				return err
			}
		}
		return nil
	})
}
