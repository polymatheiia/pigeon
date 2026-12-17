package store

import "context"

// LinkChat gives a one-to-one chat of any network a person of its own, once.
// A group has none: the call returns 0 and drops a person it had before.
func (s *Store) LinkChat(ctx context.Context, network, chatID string, isGroup bool) (personID int64, err error) {
	err = s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		var found bool
		if personID, found, err = s.Person(ctx, network, chatID); err != nil {
			return err
		}
		if isGroup {
			personID = 0
			if found {
				return s.UnlinkChat(ctx, network, chatID)
			}
			return nil
		}
		if found {
			return nil
		}
		if err = s.db.QueryRow(ctx, "INSERT INTO um_person DEFAULT VALUES RETURNING id").Scan(&personID); err != nil {
			return err
		}
		_, err = s.db.Exec(ctx, "INSERT INTO um_person_chat (network, chat_id, person_id) VALUES ($1, $2, $3)",
			network, chatID, personID)
		return err
	})
	if err != nil {
		return 0, err
	}
	return personID, nil
}

// UnlinkChat removes the chat from its person, and the person if that was
// their last chat. A chat that was never linked changes nothing.
func (s *Store) UnlinkChat(ctx context.Context, network, chatID string) error {
	_, err := s.db.Exec(ctx, "DELETE FROM um_person_chat WHERE network = $1 AND chat_id = $2", network, chatID)
	if err != nil {
		return err
	}
	_, err = s.db.Exec(ctx, "DELETE FROM um_person WHERE id NOT IN (SELECT person_id FROM um_person_chat)")
	return err
}
