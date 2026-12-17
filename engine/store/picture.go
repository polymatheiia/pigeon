package store

import (
	"context"
	"database/sql"
	"errors"
)

// Picture is a chat's profile picture as it was fetched. An empty Path means
// the network has none, which is also worth remembering for a while.
type Picture struct {
	Path      string
	FetchedMS int64
}

// Picture returns what is known of a chat's profile picture.
func (s *Store) Picture(ctx context.Context, chatID string) (p Picture, found bool, err error) {
	err = s.db.QueryRow(ctx, "SELECT path, fetched_ms FROM um_picture WHERE chat_id = $1", chatID).Scan(&p.Path, &p.FetchedMS)
	if errors.Is(err, sql.ErrNoRows) {
		return Picture{}, false, nil
	}
	return p, err == nil, err
}

// SetPicture records a fetched picture, or with an empty path that there is none.
func (s *Store) SetPicture(ctx context.Context, chatID, path string, size, nowMS int64) error {
	_, err := s.db.Exec(ctx, `
		INSERT INTO um_picture (chat_id, path, size, used_ms, fetched_ms) VALUES ($1, $2, $3, $4, $4)
		ON CONFLICT (chat_id) DO UPDATE SET path = excluded.path, size = excluded.size,
			used_ms = excluded.used_ms, fetched_ms = excluded.fetched_ms
	`, chatID, path, size, nowMS)
	return err
}

// TouchPicture records that the picture was just shown, so that eviction keeps it longer.
func (s *Store) TouchPicture(ctx context.Context, chatID string, nowMS int64) error {
	_, err := s.db.Exec(ctx, "UPDATE um_picture SET used_ms = $2 WHERE chat_id = $1 AND used_ms < $2", chatID, nowMS)
	return err
}

// deletePicture forgets the picture of a chat and returns its file, if any.
func (s *Store) deletePicture(ctx context.Context, chatID string) (paths []string, err error) {
	rows, err := s.db.Query(ctx, "DELETE FROM um_picture WHERE chat_id = $1 AND path <> '' RETURNING path", chatID)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	for rows.Next() {
		var path string
		if err = rows.Scan(&path); err != nil {
			return nil, err
		}
		paths = append(paths, path)
	}
	if err = rows.Err(); err != nil {
		return nil, err
	}
	_, err = s.db.Exec(ctx, "DELETE FROM um_picture WHERE chat_id = $1", chatID)
	return paths, err
}
