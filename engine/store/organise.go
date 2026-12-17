package store

import (
	"context"

	"go.mau.fi/util/dbutil"
)

// Snooze is a chat put off until a time. Woken means the time has come: the
// chat sits at the top until it is opened, and reminds once.
type Snooze struct {
	Network string `json:"network"`
	ChatID  string `json:"chatID"`
	UntilMS int64  `json:"untilMS"`
	Woken   bool   `json:"woken"`
}

// Organise is what the owner pinned and snoozed.
type Organise struct {
	Pinned  []ChatRef `json:"pinned"`
	Snoozed []Snooze  `json:"snoozed"`
}

// personChats returns the chat and every other chat of its person, or just the
// chat if it has none.
func (s *Store) personChats(ctx context.Context, ref ChatRef) ([]ChatRef, error) {
	id, found, err := s.Person(ctx, ref.Network, ref.ChatID)
	if err != nil || !found {
		return []ChatRef{ref}, err
	}
	return s.PersonChats(ctx, id)
}

// Pin pins or unpins a chat and, with it, every chat of the same person.
func (s *Store) Pin(ctx context.Context, ref ChatRef, pinned bool) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		chats, err := s.personChats(ctx, ref)
		if err != nil {
			return err
		}
		for _, c := range chats {
			if pinned {
				_, err = s.db.Exec(ctx, "INSERT INTO um_pin (network, chat_id) VALUES ($1, $2) ON CONFLICT DO NOTHING", c.Network, c.ChatID)
			} else {
				_, err = s.db.Exec(ctx, "DELETE FROM um_pin WHERE network = $1 AND chat_id = $2", c.Network, c.ChatID)
			}
			if err != nil {
				return err
			}
		}
		return nil
	})
}

// Snooze puts a chat and every chat of the same person off until untilMS. A
// chat already snoozed or woken gets the new time and will remind again.
func (s *Store) Snooze(ctx context.Context, ref ChatRef, untilMS int64) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		chats, err := s.personChats(ctx, ref)
		if err != nil {
			return err
		}
		for _, c := range chats {
			_, err = s.db.Exec(ctx, `
				INSERT INTO um_snooze (network, chat_id, until_ms) VALUES ($1, $2, $3)
				ON CONFLICT (network, chat_id) DO UPDATE SET until_ms = excluded.until_ms, woken = false, reminded = false
			`, c.Network, c.ChatID, untilMS)
			if err != nil {
				return err
			}
		}
		return nil
	})
}

// Unsnooze ends the snooze of a chat and its person's chats, with no reminder.
// It is what opening a woken chat and sending a message there do.
func (s *Store) Unsnooze(ctx context.Context, ref ChatRef) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		chats, err := s.personChats(ctx, ref)
		if err != nil {
			return err
		}
		for _, c := range chats {
			if _, err = s.db.Exec(ctx, "DELETE FROM um_snooze WHERE network = $1 AND chat_id = $2", c.Network, c.ChatID); err != nil {
				return err
			}
		}
		return nil
	})
}

// Organise returns every pin and snooze.
func (s *Store) Organise(ctx context.Context) (Organise, error) {
	rows, err := s.db.Query(ctx, "SELECT network, chat_id FROM um_pin ORDER BY network, chat_id")
	pinned, err := dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (c ChatRef, err error) {
		err = row.Scan(&c.Network, &c.ChatID)
		return
	}, err).AsList()
	if err != nil {
		return Organise{}, err
	}
	rows, err = s.db.Query(ctx, "SELECT network, chat_id, until_ms, woken FROM um_snooze ORDER BY until_ms, network, chat_id")
	snoozed, err := dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (n Snooze, err error) {
		err = row.Scan(&n.Network, &n.ChatID, &n.UntilMS, &n.Woken)
		return
	}, err).AsList()
	if err != nil {
		return Organise{}, err
	}
	if pinned == nil {
		pinned = []ChatRef{}
	}
	if snoozed == nil {
		snoozed = []Snooze{}
	}
	return Organise{Pinned: pinned, Snoozed: snoozed}, nil
}

// WakeDue wakes the chats whose time has come and returns, once per person,
// every chat whose reminder was not yet shown. A reminder that was not marked
// by MarkReminded, because the app died first, is returned again.
func (s *Store) WakeDue(ctx context.Context, nowMS int64) (due []ChatRef, err error) {
	err = s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		_, err := s.db.Exec(ctx, "UPDATE um_snooze SET woken = true WHERE NOT woken AND until_ms <= $1", nowMS)
		if err != nil {
			return err
		}
		rows, err := s.db.Query(ctx, "SELECT network, chat_id FROM um_snooze WHERE woken AND NOT reminded ORDER BY until_ms, network, chat_id")
		woken, err := dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (c ChatRef, err error) {
			err = row.Scan(&c.Network, &c.ChatID)
			return
		}, err).AsList()
		if err != nil {
			return err
		}
		seen := map[int64]bool{}
		for _, c := range woken {
			if person, found, err := s.Person(ctx, c.Network, c.ChatID); err != nil {
				return err
			} else if found {
				if seen[person] {
					continue
				}
				seen[person] = true
			}
			due = append(due, c)
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return due, nil
}

// MarkReminded records that the reminder of a chat and its person was shown.
func (s *Store) MarkReminded(ctx context.Context, ref ChatRef) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		chats, err := s.personChats(ctx, ref)
		if err != nil {
			return err
		}
		for _, c := range chats {
			_, err = s.db.Exec(ctx, "UPDATE um_snooze SET reminded = true WHERE network = $1 AND chat_id = $2", c.Network, c.ChatID)
			if err != nil {
				return err
			}
		}
		return nil
	})
}

// NextSnoozeMS is when the first chat still snoozed wakes.
func (s *Store) NextSnoozeMS(ctx context.Context) (ms int64, found bool, err error) {
	var next *int64
	if err = s.db.QueryRow(ctx, "SELECT MIN(until_ms) FROM um_snooze WHERE NOT woken").Scan(&next); err != nil || next == nil {
		return 0, false, err
	}
	return *next, true, nil
}

// forgetOrganising drops the pin and snooze of a chat that is gone.
func (s *Store) forgetOrganising(ctx context.Context, network, chatID string) error {
	for _, table := range []string{"um_pin", "um_snooze"} {
		if _, err := s.db.Exec(ctx, "DELETE FROM "+table+" WHERE network = $1 AND chat_id = $2", network, chatID); err != nil {
			return err
		}
	}
	return nil
}

// shareOrganising gives every chat of the person the pin and the later
// snooze that any of them has: what linking two chats does.
func (s *Store) shareOrganising(ctx context.Context, personID int64) error {
	chats, err := s.PersonChats(ctx, personID)
	if err != nil || len(chats) < 2 {
		return err
	}
	var pinned bool
	var until *int64
	for _, c := range chats {
		var one bool
		if err = s.db.QueryRow(ctx, "SELECT EXISTS (SELECT 1 FROM um_pin WHERE network = $1 AND chat_id = $2)", c.Network, c.ChatID).Scan(&one); err != nil {
			return err
		}
		pinned = pinned || one
		var at *int64
		if err = s.db.QueryRow(ctx, "SELECT MAX(until_ms) FROM um_snooze WHERE network = $1 AND chat_id = $2", c.Network, c.ChatID).Scan(&at); err != nil {
			return err
		}
		if at != nil && (until == nil || *at > *until) {
			until = at
		}
	}
	if pinned {
		if err = s.Pin(ctx, chats[0], true); err != nil {
			return err
		}
	}
	if until != nil {
		return s.Snooze(ctx, chats[0], *until)
	}
	return nil
}
