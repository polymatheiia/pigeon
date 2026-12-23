package store

import (
	"context"
	"errors"

	"go.mau.fi/util/dbutil"
)

// ErrNoPerson means a person does not exist, or the chat has none.
var ErrNoPerson = errors.New("no such person")

// ChatRef names a chat of one network.
type ChatRef struct {
	Network string `json:"network"`
	ChatID  string `json:"chatID"`
}

// LinkChat gives a one-to-one chat of any network a person of its own, once.
// A group has none: the call returns 0 and drops a person it had before.
func (s *Store) LinkChat(ctx context.Context, network, chatID string, isGroup bool) (personID int64, err error) {
	err = s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		var found bool
		if personID, found, err = s.Person(ctx, network, chatID); err != nil {
			return err
		}
		if isGroup {
			if found {
				// A group has no person, so what was the person's pin is the chat's.
				if err = s.giveChatOrganising(ctx, personID, ChatRef{network, chatID}); err != nil {
					return err
				}
				personID = 0
				return s.unlinkChat(ctx, network, chatID)
			}
			personID = 0
			return nil
		}
		if found {
			return nil
		}
		personID, err = s.newPerson(ctx, ChatRef{network, chatID})
		return err
	})
	if err != nil {
		return 0, err
	}
	return personID, nil
}

// newPerson makes a person of the chats and folds the pin and snooze each of
// them had on its own into the person's.
func (s *Store) newPerson(ctx context.Context, chats ...ChatRef) (personID int64, err error) {
	if err = s.db.QueryRow(ctx, "INSERT INTO um_person DEFAULT VALUES RETURNING id").Scan(&personID); err != nil {
		return 0, err
	}
	for _, c := range chats {
		if _, err = s.db.Exec(ctx, "INSERT INTO um_person_chat (network, chat_id, person_id) VALUES ($1, $2, $3)",
			c.Network, c.ChatID, personID); err != nil {
			return 0, err
		}
		if err = s.foldChatOrganising(ctx, personID, c); err != nil {
			return 0, err
		}
	}
	return personID, nil
}

// UnlinkChat removes the chat from its person, and the person if that was
// their last chat, with its pin and snooze. A chat taken off a person who has
// other chats keeps the pin and snooze as its own. A chat that was never linked
// changes nothing. The owner's choice is kept (see Unlinked) until ForgetUnlinked.
func (s *Store) UnlinkChat(ctx context.Context, network, chatID string) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		if _, err := s.db.Exec(ctx, "INSERT OR IGNORE INTO um_unlinked (network, chat_id) VALUES ($1, $2)", network, chatID); err != nil {
			return err
		}
		return s.unlinkChat(ctx, network, chatID)
	})
}

// Unlinked returns the chats the owner took off their person: nothing gives them one by itself.
func (s *Store) Unlinked(ctx context.Context) (map[ChatRef]bool, error) {
	rows, err := s.db.Query(ctx, "SELECT network, chat_id FROM um_unlinked")
	refs, err := dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (c ChatRef, err error) {
		err = row.Scan(&c.Network, &c.ChatID)
		return
	}, err).AsList()
	if err != nil {
		return nil, err
	}
	out := make(map[ChatRef]bool, len(refs))
	for _, c := range refs {
		out[c] = true
	}
	return out, nil
}

// ForgetUnlinked ends the owner's choice: the owner links the chat again.
func (s *Store) ForgetUnlinked(ctx context.Context, network, chatID string) error {
	_, err := s.db.Exec(ctx, "DELETE FROM um_unlinked WHERE network = $1 AND chat_id = $2", network, chatID)
	return err
}

func (s *Store) unlinkChat(ctx context.Context, network, chatID string) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		person, found, err := s.Person(ctx, network, chatID)
		if err != nil {
			return err
		}
		if found {
			var chats int
			if err = s.db.QueryRow(ctx, "SELECT COUNT(*) FROM um_person_chat WHERE person_id = $1", person).Scan(&chats); err != nil {
				return err
			}
			if chats > 1 {
				if err = s.giveChatOrganising(ctx, person, ChatRef{network, chatID}); err != nil {
					return err
				}
			}
		}
		if _, err = s.db.Exec(ctx, "DELETE FROM um_person_chat WHERE network = $1 AND chat_id = $2", network, chatID); err != nil {
			return err
		}
		_, err = s.db.Exec(ctx, "DELETE FROM um_person WHERE id NOT IN (SELECT person_id FROM um_person_chat)")
		return err
	})
}

// PersonChats returns the chats of a person, in a fixed order.
func (s *Store) PersonChats(ctx context.Context, personID int64) ([]ChatRef, error) {
	rows, err := s.db.Query(ctx, "SELECT network, chat_id FROM um_person_chat WHERE person_id = $1 ORDER BY network, chat_id", personID)
	return dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (c ChatRef, err error) {
		err = row.Scan(&c.Network, &c.ChatID)
		return
	}, err).AsList()
}

// MergePersons moves every chat of drop to keep and removes drop. Only an
// explicit call does this, and no message moves: chats stay as stored. A
// message request among the moved chats is accepted.
func (s *Store) MergePersons(ctx context.Context, keep, drop int64) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		for _, id := range []int64{keep, drop} {
			var exists bool
			err := s.db.QueryRow(ctx, "SELECT EXISTS (SELECT 1 FROM um_person WHERE id = $1)", id).Scan(&exists)
			if err != nil {
				return err
			} else if !exists {
				return ErrNoPerson
			}
		}
		if keep == drop {
			return nil
		}
		_, err := s.db.Exec(ctx, `
			UPDATE um_chat SET request = false WHERE id IN
				(SELECT chat_id FROM um_person_chat WHERE person_id = $1 AND network = $2)
		`, drop, NetworkMessenger)
		if err != nil {
			return err
		}
		if _, err = s.db.Exec(ctx, "UPDATE um_person_chat SET person_id = $1 WHERE person_id = $2", keep, drop); err != nil {
			return err
		}
		// What the owner chose for the person that stays wins; otherwise the other's choice carries over.
		_, err = s.db.Exec(ctx, `
			UPDATE um_person SET
				name = CASE WHEN name = '' THEN (SELECT name FROM um_person WHERE id = $2) ELSE name END,
				picture_network = CASE WHEN picture_chat = '' THEN (SELECT picture_network FROM um_person WHERE id = $2) ELSE picture_network END,
				picture_chat = CASE WHEN picture_chat = '' THEN (SELECT picture_chat FROM um_person WHERE id = $2) ELSE picture_chat END
			WHERE id = $1
		`, keep, drop)
		if err != nil {
			return err
		}
		if err = s.mergeOrganising(ctx, keep, drop); err != nil {
			return err
		}
		if err = s.mergeFolders(ctx, keep, drop); err != nil {
			return err
		}
		_, err = s.db.Exec(ctx, "DELETE FROM um_person WHERE id = $1", drop)
		return err
	})
}

// SplitChat takes a chat out of a person that has other chats and gives it a
// person of its own, with its messages as they were. A chat that is alone, or
// has no person, is left as it is. It returns the chat's person, 0 if none.
func (s *Store) SplitChat(ctx context.Context, network, chatID string) (personID int64, err error) {
	err = s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		var found bool
		if personID, found, err = s.Person(ctx, network, chatID); err != nil || !found {
			return err
		}
		var others int
		err = s.db.QueryRow(ctx, "SELECT COUNT(*) FROM um_person_chat WHERE person_id = $1", personID).Scan(&others)
		if err != nil || others < 2 {
			return err
		}
		old := personID
		if err = s.db.QueryRow(ctx, "INSERT INTO um_person DEFAULT VALUES RETURNING id").Scan(&personID); err != nil {
			return err
		}
		if _, err = s.db.Exec(ctx, "UPDATE um_person_chat SET person_id = $3 WHERE network = $1 AND chat_id = $2",
			network, chatID, personID); err != nil {
			return err
		}
		// The chat stays pinned and snoozed if the person was.
		if err = s.copyPersonOrganising(ctx, old, personID); err != nil {
			return err
		}
		return s.copyPersonFolders(ctx, old, personID)
	})
	if err != nil {
		return 0, err
	}
	return personID, nil
}

// PersonOfAll returns the person of every linked chat.
func (s *Store) PersonOfAll(ctx context.Context) (map[ChatRef]int64, error) {
	rows, err := s.db.Query(ctx, "SELECT network, chat_id, person_id FROM um_person_chat")
	type link struct {
		ref    ChatRef
		person int64
	}
	links, err := dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (l link, err error) {
		err = row.Scan(&l.ref.Network, &l.ref.ChatID, &l.person)
		return
	}, err).AsList()
	if err != nil {
		return nil, err
	}
	out := make(map[ChatRef]int64, len(links))
	for _, l := range links {
		out[l.ref] = l.person
	}
	return out, nil
}

// LastIncomingMS is when someone else last wrote in the chat, 0 if never.
func (s *Store) LastIncomingMS(ctx context.Context, chatID string) (ms int64, err error) {
	err = s.db.QueryRow(ctx, "SELECT COALESCE(MAX(timestamp_ms), 0) FROM um_message WHERE chat_id = $1 AND NOT from_me AND notice = ''", chatID).Scan(&ms)
	return
}

// pairOf puts two chats in one fixed order.
func pairOf(a, b ChatRef) (ChatRef, ChatRef) {
	if a.Network > b.Network || a.Network == b.Network && a.ChatID > b.ChatID {
		return b, a
	}
	return a, b
}

// DismissLink records that the owner does not want these two chats linked, for
// good, whichever persons they belong to later.
func (s *Store) DismissLink(ctx context.Context, a, b ChatRef) error {
	a, b = pairOf(a, b)
	_, err := s.db.Exec(ctx, `INSERT OR IGNORE INTO um_dismissed (network_a, chat_a, network_b, chat_b) VALUES ($1, $2, $3, $4)`,
		a.Network, a.ChatID, b.Network, b.ChatID)
	return err
}

// DismissedLinks returns every pair that was turned down, each in a fixed order.
func (s *Store) DismissedLinks(ctx context.Context) (map[[2]ChatRef]bool, error) {
	rows, err := s.db.Query(ctx, "SELECT network_a, chat_a, network_b, chat_b FROM um_dismissed")
	pairs, err := dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (p [2]ChatRef, err error) {
		err = row.Scan(&p[0].Network, &p[0].ChatID, &p[1].Network, &p[1].ChatID)
		return
	}, err).AsList()
	if err != nil {
		return nil, err
	}
	out := make(map[[2]ChatRef]bool, len(pairs))
	for _, p := range pairs {
		out[p] = true
	}
	return out, nil
}

// IsDismissed says whether the pair was turned down.
func IsDismissed(dismissed map[[2]ChatRef]bool, a, b ChatRef) bool {
	a, b = pairOf(a, b)
	return dismissed[[2]ChatRef{a, b}]
}

// PersonProfile is the name and picture the owner chose for a person. Empty
// means no choice: the newest chat's name and picture show.
type PersonProfile struct {
	Name    string
	Picture ChatRef
}

// PersonProfiles returns the choices made, by person.
func (s *Store) PersonProfiles(ctx context.Context) (map[int64]PersonProfile, error) {
	rows, err := s.db.Query(ctx, "SELECT id, name, picture_network, picture_chat FROM um_person WHERE name <> '' OR picture_chat <> ''")
	type entry struct {
		id      int64
		profile PersonProfile
	}
	entries, err := dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (e entry, err error) {
		err = row.Scan(&e.id, &e.profile.Name, &e.profile.Picture.Network, &e.profile.Picture.ChatID)
		return
	}, err).AsList()
	if err != nil {
		return nil, err
	}
	out := make(map[int64]PersonProfile, len(entries))
	for _, e := range entries {
		out[e.id] = e.profile
	}
	return out, nil
}

// SetPersonName sets the name the person shows under; empty goes back to the newest chat's.
func (s *Store) SetPersonName(ctx context.Context, personID int64, name string) error {
	return s.setPerson(ctx, personID, "UPDATE um_person SET name = $2 WHERE id = $1", name)
}

// SetPersonPicture sets whose chat's picture the person shows; the zero ChatRef goes back to the newest chat's.
func (s *Store) SetPersonPicture(ctx context.Context, personID int64, chat ChatRef) error {
	return s.setPerson(ctx, personID, "UPDATE um_person SET picture_network = $2, picture_chat = $3 WHERE id = $1", chat.Network, chat.ChatID)
}

func (s *Store) setPerson(ctx context.Context, personID int64, query string, args ...any) error {
	result, err := s.db.Exec(ctx, query, append([]any{personID}, args...)...)
	if err != nil {
		return err
	}
	if n, err := result.RowsAffected(); err != nil {
		return err
	} else if n == 0 {
		return ErrNoPerson
	}
	return nil
}
