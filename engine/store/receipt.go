package store

import "context"

// SetReceiptOwed notes whether the network still has to be told that a chat was read here. It is kept on this phone
// and is not part of the backup.
func (s *Store) SetReceiptOwed(ctx context.Context, chatID string, owed bool) error {
	var err error
	if owed {
		_, err = s.db.Exec(ctx, "INSERT OR IGNORE INTO um_receipt_owed (chat_id) VALUES ($1)", chatID)
	} else {
		_, err = s.db.Exec(ctx, "DELETE FROM um_receipt_owed WHERE chat_id = $1", chatID)
	}
	return err
}

// ReceiptOwed says whether the network still has to be told that the chat was read here.
func (s *Store) ReceiptOwed(ctx context.Context, chatID string) (bool, error) {
	var found int
	err := s.db.QueryRow(ctx, "SELECT COUNT(*) FROM um_receipt_owed WHERE chat_id = $1", chatID).Scan(&found)
	return found > 0, err
}
