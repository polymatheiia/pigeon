package backup

import (
	"context"

	"go.mau.fi/util/dbutil"

	"unifiedmessenger/engine/store"
)

// Install adds the backup's own tables and the triggers that note every message
// or chat the store deletes. A backup removes content only for these notes:
// absence from the store is never a reason. It is safe to call on every start.
func Install(ctx context.Context, st *store.Store) error {
	for _, q := range []string{
		`CREATE TABLE IF NOT EXISTS um_backup_tomb (
			kind    TEXT   NOT NULL,
			id      TEXT   NOT NULL,
			chat_id TEXT   NOT NULL,
			ts      BIGINT NOT NULL
		)`,
		// What this install last wrote to which backup folder, to skip pieces that did not change.
		`CREATE TABLE IF NOT EXISTS um_backup_state (
			folder_id TEXT NOT NULL,
			logical   TEXT NOT NULL,
			digest    TEXT NOT NULL,
			PRIMARY KEY (folder_id, logical)
		)`,
		`CREATE TRIGGER IF NOT EXISTS um_backup_msg_deleted AFTER DELETE ON um_message
			BEGIN INSERT INTO um_backup_tomb (kind, id, chat_id, ts) VALUES ('msg', old.id, old.chat_id, old.timestamp_ms); END`,
		`CREATE TRIGGER IF NOT EXISTS um_backup_link_deleted AFTER DELETE ON um_person_chat
			BEGIN INSERT INTO um_backup_tomb (kind, id, chat_id, ts) VALUES ('link', old.network || char(0) || old.chat_id, old.chat_id, 0); END`,
		`CREATE TRIGGER IF NOT EXISTS um_backup_chat_deleted AFTER DELETE ON um_chat
			BEGIN INSERT INTO um_backup_tomb (kind, id, chat_id, ts) VALUES ('chat', old.id, old.id, 0); END`,
	} {
		if _, err := st.DB().Exec(ctx, q); err != nil {
			return err
		}
	}
	return nil
}

type tomb struct {
	Kind, ID, ChatID string
	TS               int64
}

func tombs(ctx context.Context, st *store.Store) ([]tomb, error) {
	rows, err := st.DB().Query(ctx, "SELECT kind, id, chat_id, ts FROM um_backup_tomb ORDER BY rowid")
	return dbutil.NewRowIterWithError(rows, func(r dbutil.Scannable) (t tomb, err error) {
		err = r.Scan(&t.Kind, &t.ID, &t.ChatID, &t.TS)
		return
	}, err).AsList()
}

// clearTombs forgets the notes up to and including the one with this row count taken.
func clearTombs(ctx context.Context, st *store.Store, upTo int) error {
	_, err := st.DB().Exec(ctx, "DELETE FROM um_backup_tomb WHERE rowid IN (SELECT rowid FROM um_backup_tomb ORDER BY rowid LIMIT $1)", upTo)
	return err
}
