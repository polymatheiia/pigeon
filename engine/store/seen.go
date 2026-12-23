package store

import (
	"context"
	"database/sql"
	"errors"
)

// SetSeenMS notes that the owner has read the chat up to a time. It never moves back.
func (s *Store) SetSeenMS(ctx context.Context, chatID string, ms int64) error {
	_, err := s.db.Exec(ctx, `INSERT INTO um_seen (chat_id, seen_ms) VALUES ($1, $2)
		ON CONFLICT (chat_id) DO UPDATE SET seen_ms = MAX(seen_ms, excluded.seen_ms)`, chatID, ms)
	return err
}

// SeenMS is the time that SetSeenMS noted, or 0.
func (s *Store) SeenMS(ctx context.Context, chatID string) (ms int64, err error) {
	err = s.db.QueryRow(ctx, "SELECT seen_ms FROM um_seen WHERE chat_id = $1", chatID).Scan(&ms)
	if errors.Is(err, sql.ErrNoRows) {
		return 0, nil
	}
	return ms, err
}
