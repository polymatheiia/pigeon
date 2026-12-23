package store

import (
	"context"

	"go.mau.fi/util/dbutil"
)

// TakeTimers copies what the bridge knows of the messages that disappear, from its table in this database.
func (s *Store) TakeTimers(ctx context.Context) error {
	_, err := s.db.Exec(ctx, `INSERT INTO um_timed (message_id, expires_ms)
		SELECT d.mxid, COALESCE(d.disappear_at, 0) / 1000000 FROM disappearing_message d JOIN um_message m ON m.id = d.mxid WHERE true
		ON CONFLICT (message_id) DO UPDATE SET expires_ms = excluded.expires_ms WHERE um_timed.expires_ms <> excluded.expires_ms`)
	return err
}

// SetTimed notes that a message disappears at a time, or at one not known yet (0).
func (s *Store) SetTimed(ctx context.Context, messageID string, expiresMS int64) error {
	_, err := s.db.Exec(ctx, `INSERT INTO um_timed (message_id, expires_ms) VALUES ($1, $2)
		ON CONFLICT (message_id) DO UPDATE SET expires_ms = excluded.expires_ms`, messageID, expiresMS)
	return err
}

// Expired returns the chat and the ID of every message whose time has run out.
func (s *Store) Expired(ctx context.Context, nowMS int64) ([]Message, error) {
	rows, err := s.db.Query(ctx, `SELECT m.chat_id, m.id FROM um_timed t JOIN um_message m ON m.id = t.message_id
		WHERE t.expires_ms > 0 AND t.expires_ms <= $1`, nowMS)
	return dbutil.NewRowIterWithError(rows, func(r dbutil.Scannable) (m Message, err error) {
		err = r.Scan(&m.ChatID, &m.ID)
		return
	}, err).AsList()
}
