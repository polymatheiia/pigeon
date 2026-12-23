package store

import (
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"
)

func tombs(t *testing.T, s *Store) []Tombstone {
	t.Helper()
	got, err := s.Tombstones(ctx)
	require.NoError(t, err)
	return got
}

func TestNothingIsNotedUntilTombstonesAreEnabled(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m0", ChatID: "c1", Body: "x", TimestampMS: 1})
	_, err := s.DeleteMessage(ctx, "m0")
	require.NoError(t, err)
	require.Empty(t, tombs(t, s))
}

func TestTombstonesNoteDeletesNotEdits(t *testing.T) {
	s := open(t)
	require.NoError(t, s.EnableTombstones(ctx))
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "hello", TimestampMS: 1000})
	insert(t, s, Message{ID: "m2", ChatID: "c1", Body: "world", TimestampMS: 2000})
	require.NoError(t, s.EditMessage(ctx, "m1", "edited"))
	require.Empty(t, tombs(t, s))
	_, err := s.DeleteMessage(ctx, "m2")
	require.NoError(t, err)
	require.Equal(t, []Tombstone{{Kind: "msg", ID: "m2", ChatID: "c1", TS: 2000}}, tombs(t, s))
}

func TestTombstonesNoteChatAndLinkDeletes(t *testing.T) {
	s := open(t)
	require.NoError(t, s.EnableTombstones(ctx))
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "A"}))
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "x", TimestampMS: 1})
	_, err := s.DeleteChat(ctx, "c1")
	require.NoError(t, err)
	kinds := map[string]bool{}
	for _, n := range tombs(t, s) {
		kinds[n.Kind+":"+n.ID] = true
	}
	require.True(t, kinds["chat:c1"], "%v", kinds)
	require.True(t, kinds["msg:m1"], "%v", kinds)
	require.True(t, kinds["link:"+NetworkMessenger+"\x00c1"], "%v", kinds)
}

func TestClearTombstonesKeepsNewerAndEnableIsIdempotent(t *testing.T) {
	s := open(t)
	require.NoError(t, s.EnableTombstones(ctx))
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "x", TimestampMS: 1})
	insert(t, s, Message{ID: "m2", ChatID: "c1", Body: "y", TimestampMS: 2})
	_, _ = s.DeleteMessage(ctx, "m1")
	_, _ = s.DeleteMessage(ctx, "m2")
	require.NoError(t, s.ClearTombstones(ctx, 1))
	got := tombs(t, s)
	require.Len(t, got, 1)
	require.Equal(t, "m2", got[0].ID)
	require.NoError(t, s.EnableTombstones(ctx))
	require.Len(t, tombs(t, s), 1)
	insert(t, s, Message{ID: "m3", ChatID: "c1", Body: "z", TimestampMS: 3})
	_, _ = s.DeleteMessage(ctx, "m3")
	require.Len(t, tombs(t, s), 2, "a second enable must not install a second trigger")
}

func TestBackupStateByFolder(t *testing.T) {
	s := open(t)
	got, err := s.BackupState(ctx, "f1")
	require.NoError(t, err)
	require.Empty(t, got)
	require.NoError(t, s.SetBackupState(ctx, "f1", map[string]string{"app": "d1", "chat/c1/2026-01": "d2"}))
	require.NoError(t, s.SetBackupState(ctx, "f2", map[string]string{"app": "other"}))
	require.NoError(t, s.SetBackupState(ctx, "f1", map[string]string{"app": "d3"}))
	got, err = s.BackupState(ctx, "f1")
	require.NoError(t, err)
	require.Equal(t, map[string]string{"app": "d3", "chat/c1/2026-01": "d2"}, got)
}

// A phone that ran the backup before the store owned these tables has them, and notes in them.
func TestUpgradeKeepsTombstonesAndStateTheBackupMadeItself(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	s := openAt(t, path)
	for _, q := range []string{
		"DROP TABLE um_backup_tomb", "DROP TABLE um_backup_state", "DROP TABLE um_pin_person", "DROP TABLE um_snooze_person", "DROP TABLE um_folder_chat", "DROP TABLE um_folder_person", "DROP TABLE um_folder", "DROP TABLE um_unlinked", "DROP TABLE um_receipt_owed", "DROP TABLE um_call", "DROP TABLE um_seen", "DROP TABLE um_timed", "DROP TRIGGER um_call_gone", "DROP TABLE um_message_fts", "DROP TRIGGER um_message_fts_insert", "DROP TRIGGER um_message_fts_update", "DROP TRIGGER um_message_fts_delete", "DROP TRIGGER um_media_fts_insert", "DROP TRIGGER um_media_fts_update", "DROP TRIGGER um_media_fts_delete", "ALTER TABLE um_message DROP COLUMN notice",
		"ALTER TABLE um_scheduled ADD COLUMN reply_to TEXT NOT NULL DEFAULT ''", // what version 15 still has
		"UPDATE um_version SET version = 12",
		`CREATE TABLE um_backup_tomb (kind TEXT NOT NULL, id TEXT NOT NULL, chat_id TEXT NOT NULL, ts BIGINT NOT NULL)`,
		`CREATE TABLE um_backup_state (folder_id TEXT NOT NULL, logical TEXT NOT NULL, digest TEXT NOT NULL, PRIMARY KEY (folder_id, logical))`,
		`CREATE TRIGGER um_backup_msg_deleted AFTER DELETE ON um_message
			BEGIN INSERT INTO um_backup_tomb (kind, id, chat_id, ts) VALUES ('msg', old.id, old.chat_id, old.timestamp_ms); END`,
		"INSERT INTO um_backup_tomb VALUES ('msg', 'old', 'c1', 5)",
		"INSERT INTO um_backup_state VALUES ('f', 'app', 'd')",
	} {
		_, err := s.DB().Exec(ctx, q)
		require.NoError(t, err, q)
	}
	require.NoError(t, s.DB().RawDB.Close())
	s = openAt(t, path)
	require.Equal(t, []Tombstone{{Kind: "msg", ID: "old", ChatID: "c1", TS: 5}}, tombs(t, s))
	got, err := s.BackupState(ctx, "f")
	require.NoError(t, err)
	require.Equal(t, map[string]string{"app": "d"}, got)
	require.NoError(t, s.EnableTombstones(ctx)) // the old trigger is the same trigger
	insert(t, s, Message{ID: "m", ChatID: "c1", Body: "x", TimestampMS: 1})
	_, _ = s.DeleteMessage(ctx, "m")
	require.Len(t, tombs(t, s), 2)
}
