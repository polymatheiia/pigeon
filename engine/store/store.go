// Package store keeps the chats and messages the app shows.
package store

import (
	"context"
	"embed"
	"fmt"
	"slices"

	"go.mau.fi/util/dbutil"
)

type Chat struct {
	ID             string `json:"id"`
	Name           string `json:"name"`
	Preview        string `json:"preview"`
	Network        string `json:"network"`
	AccountID      string `json:"accountID"`
	IsGroup        bool   `json:"isGroup"`
	LastActivityMS int64  `json:"lastActivityMS"`
}

type Message struct {
	ID          string `json:"id"`
	ChatID      string `json:"chatID"`
	SenderID    string `json:"senderID"`
	SenderName  string `json:"senderName"`
	Body        string `json:"body"`
	Status      string `json:"status"`
	TimestampMS int64  `json:"timestampMS"`
	FromMe      bool   `json:"fromMe"`
}

//go:embed *.sql
var upgradeFiles embed.FS

var upgrades = dbutil.BuildUpgradeTable().WithFS(upgradeFiles).Finish()

type Store struct {
	db *dbutil.Database
}

// Open creates or upgrades the um_ tables. They have their own version table
// because bridgev2 replaces the upgrade table on the shared handle.
func Open(ctx context.Context, db *dbutil.Database) (*Store, error) {
	child := db.Child("um_version", upgrades, dbutil.NoopLogger)
	if err := child.Upgrade(ctx); err != nil {
		return nil, fmt.Errorf("upgrade store: %w", err)
	}
	s := &Store{db: child}
	// A send that was in flight when the process died may or may not have arrived.
	if _, err := s.db.Exec(ctx, "UPDATE um_message SET status='unknown' WHERE status='pending'"); err != nil {
		return nil, fmt.Errorf("settle pending messages: %w", err)
	}
	return s, nil
}

// DB is the handle shared with whoever keeps more tables in the same database.
func (s *Store) DB() *dbutil.Database {
	return s.db
}

// UpsertChat adds or updates a chat. Blank fields and older previews never
// overwrite what is already stored.
func (s *Store) UpsertChat(ctx context.Context, c Chat) error {
	_, err := s.db.Exec(ctx, `
		INSERT INTO um_chat (id, name, preview, network, account_id, is_group, last_activity_ms)
		VALUES ($1, $2, $3, $4, $5, $6, $7)
		ON CONFLICT (id) DO UPDATE SET
			name = CASE WHEN excluded.name = '' THEN um_chat.name ELSE excluded.name END,
			preview = CASE
				WHEN excluded.preview = '' OR excluded.last_activity_ms < um_chat.last_activity_ms
				THEN um_chat.preview ELSE excluded.preview END,
			network = CASE WHEN excluded.network = '' THEN um_chat.network ELSE excluded.network END,
			account_id = CASE WHEN excluded.account_id = '' THEN um_chat.account_id ELSE excluded.account_id END,
			is_group = excluded.is_group,
			last_activity_ms = MAX(um_chat.last_activity_ms, excluded.last_activity_ms)
	`, c.ID, c.Name, c.Preview, c.Network, c.AccountID, c.IsGroup, c.LastActivityMS)
	return err
}

// Chats returns all chats, newest first.
func (s *Store) Chats(ctx context.Context) ([]Chat, error) {
	rows, err := s.db.Query(ctx, `
		SELECT id, name, preview, network, account_id, is_group, last_activity_ms
		FROM um_chat ORDER BY last_activity_ms DESC, id
	`)
	return dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (c Chat, err error) {
		err = row.Scan(&c.ID, &c.Name, &c.Preview, &c.Network, &c.AccountID, &c.IsGroup, &c.LastActivityMS)
		return
	}, err).AsList()
}

// UpsertMessage stores a message, creating its chat if needed. An empty status
// keeps the stored one.
func (s *Store) UpsertMessage(ctx context.Context, m Message) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		_, err := s.db.Exec(ctx, `
			INSERT INTO um_message (id, chat_id, sender_id, sender_name, body, status, timestamp_ms, from_me)
			VALUES ($1, $2, $3, $4, $5, $6, $7, $8)
			ON CONFLICT (id) DO UPDATE SET
				chat_id = excluded.chat_id,
				sender_id = excluded.sender_id,
				sender_name = excluded.sender_name,
				body = excluded.body,
				status = CASE WHEN excluded.status = '' THEN um_message.status ELSE excluded.status END,
				timestamp_ms = excluded.timestamp_ms,
				from_me = excluded.from_me
		`, m.ID, m.ChatID, m.SenderID, m.SenderName, m.Body, m.Status, m.TimestampMS, m.FromMe)
		if err != nil {
			return err
		}
		// Only create a missing chat: UpsertChat would reset is_group.
		_, err = s.db.Exec(ctx, `
			INSERT INTO um_chat (id, name, preview, network, account_id, is_group, last_activity_ms)
			VALUES ($1, '', '', '', '', false, 0) ON CONFLICT (id) DO NOTHING
		`, m.ChatID)
		if err != nil {
			return err
		}
		return s.refreshPreview(ctx, m.ChatID)
	})
}

// refreshPreview sets the preview to the newest stored message, so that edited
// and deleted text does not linger in the chat list.
func (s *Store) refreshPreview(ctx context.Context, chatID string) error {
	_, err := s.db.Exec(ctx, `
		UPDATE um_chat SET
			preview = COALESCE((SELECT body FROM um_message WHERE chat_id = $1
				ORDER BY timestamp_ms DESC, id DESC LIMIT 1), ''),
			last_activity_ms = MAX(last_activity_ms, COALESCE(
				(SELECT MAX(timestamp_ms) FROM um_message WHERE chat_id = $1), 0))
		WHERE id = $1
	`, chatID)
	return err
}

func (s *Store) DeleteMessage(ctx context.Context, id string) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		rows, err := s.db.Query(ctx, "DELETE FROM um_message WHERE id = $1 RETURNING chat_id", id)
		chatIDs, err := dbutil.NewRowIterWithError(rows, dbutil.ScanSingleColumn[string], err).AsList()
		if err != nil {
			return err
		}
		for _, chatID := range chatIDs {
			if err = s.refreshPreview(ctx, chatID); err != nil {
				return err
			}
		}
		return nil
	})
}

// EditMessage replaces the text of a stored message. Unknown IDs are ignored.
func (s *Store) EditMessage(ctx context.Context, id, body string) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		rows, err := s.db.Query(ctx, "UPDATE um_message SET body = $2 WHERE id = $1 RETURNING chat_id", id, body)
		chatIDs, err := dbutil.NewRowIterWithError(rows, dbutil.ScanSingleColumn[string], err).AsList()
		if err != nil {
			return err
		}
		for _, chatID := range chatIDs {
			if err = s.refreshPreview(ctx, chatID); err != nil {
				return err
			}
		}
		return nil
	})
}

// Messages returns up to limit messages older than beforeMS, oldest first.
func (s *Store) Messages(ctx context.Context, chatID string, beforeMS int64, limit int) ([]Message, error) {
	rows, err := s.db.Query(ctx, `
		SELECT id, chat_id, sender_id, sender_name, body, status, timestamp_ms, from_me
		FROM um_message WHERE chat_id = $1 AND timestamp_ms < $2
		ORDER BY timestamp_ms DESC, id DESC LIMIT $3
	`, chatID, beforeMS, limit)
	messages, err := dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (m Message, err error) {
		err = row.Scan(&m.ID, &m.ChatID, &m.SenderID, &m.SenderName, &m.Body, &m.Status, &m.TimestampMS, &m.FromMe)
		return
	}, err).AsList()
	slices.Reverse(messages)
	return messages, err
}

// SetStatus sets "", "pending", "sent", "failed" or "unknown".
func (s *Store) SetStatus(ctx context.Context, messageID, status string) error {
	_, err := s.db.Exec(ctx, "UPDATE um_message SET status = $2 WHERE id = $1", messageID, status)
	return err
}
