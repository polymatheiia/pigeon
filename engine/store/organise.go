package store

import (
	"cmp"
	"context"
	"slices"

	"go.mau.fi/util/dbutil"
)

// Pins and snoozes belong to a person: one row for the person, whatever number
// of chats they have (um_pin_person, um_snooze_person). A chat with no person (a
// group, or a chat nobody linked) keeps a row of its own (um_pin, um_snooze). A
// chat has rows of one kind only: linking it to a person folds its own rows into
// the person's, and taking it off a person that has other chats gives it a copy.
// The calls here take a chat and find its person, so the app speaks of chats.

// Snooze is a chat put off until a time. Woken means the time has come: the
// chat sits at the top until it is opened, and reminds once.
type Snooze struct {
	Network string `json:"network"`
	ChatID  string `json:"chatID"`
	UntilMS int64  `json:"untilMS"`
	Woken   bool   `json:"woken"`
}

// Organise is what the owner pinned and snoozed, by chat: a person's pin or
// snooze is told of once for each of their chats.
type Organise struct {
	Pinned  []ChatRef `json:"pinned"`
	Snoozed []Snooze  `json:"snoozed"`
}

// PersonSnooze is a person put off until a time.
type PersonSnooze struct {
	PersonID int64
	UntilMS  int64
	Woken    bool
}

// PersonOrganise is what the owner pinned and snoozed, as it is kept: by person,
// and by chat for the chats that have none.
type PersonOrganise struct {
	PinnedPeople  []int64
	SnoozedPeople []PersonSnooze
	Pinned        []ChatRef
	Snoozed       []Snooze
}

// Pin pins or unpins a chat and, with it, its whole person.
func (s *Store) Pin(ctx context.Context, ref ChatRef, pinned bool) error {
	// The person is looked up and the row written in one transaction, so a link between cannot leave a chat-keyed row.
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		return s.pinTxn(ctx, ref, pinned)
	})
}

func (s *Store) pinTxn(ctx context.Context, ref ChatRef, pinned bool) error {
	person, found, err := s.Person(ctx, ref.Network, ref.ChatID)
	if err != nil {
		return err
	}
	switch {
	case found && pinned:
		_, err = s.db.Exec(ctx, "INSERT INTO um_pin_person (person_id) VALUES ($1) ON CONFLICT DO NOTHING", person)
	case found:
		_, err = s.db.Exec(ctx, "DELETE FROM um_pin_person WHERE person_id = $1", person)
	case pinned:
		_, err = s.db.Exec(ctx, "INSERT INTO um_pin (network, chat_id) VALUES ($1, $2) ON CONFLICT DO NOTHING", ref.Network, ref.ChatID)
	default:
		_, err = s.db.Exec(ctx, "DELETE FROM um_pin WHERE network = $1 AND chat_id = $2", ref.Network, ref.ChatID)
	}
	return err
}

// Snooze puts a chat and its person off until untilMS. A chat already snoozed or
// woken gets the new time and will remind again.
func (s *Store) Snooze(ctx context.Context, ref ChatRef, untilMS int64) error {
	// The person is looked up and the row written in one transaction, so a link between cannot leave a chat-keyed row.
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		return s.snoozeTxn(ctx, ref, untilMS)
	})
}

func (s *Store) snoozeTxn(ctx context.Context, ref ChatRef, untilMS int64) error {
	person, found, err := s.Person(ctx, ref.Network, ref.ChatID)
	if err != nil {
		return err
	}
	if found {
		_, err = s.db.Exec(ctx, `
			INSERT INTO um_snooze_person (person_id, until_ms) VALUES ($1, $2)
			ON CONFLICT (person_id) DO UPDATE SET until_ms = excluded.until_ms, woken = false, reminded = false
		`, person, untilMS)
		return err
	}
	_, err = s.db.Exec(ctx, `
		INSERT INTO um_snooze (network, chat_id, until_ms) VALUES ($1, $2, $3)
		ON CONFLICT (network, chat_id) DO UPDATE SET until_ms = excluded.until_ms, woken = false, reminded = false
	`, ref.Network, ref.ChatID, untilMS)
	return err
}

// Unsnooze ends the snooze of a chat and its person, with no reminder. It is
// what opening a woken chat and sending a message there do.
func (s *Store) Unsnooze(ctx context.Context, ref ChatRef) error {
	// The person is looked up and the row written in one transaction, so a link between cannot leave a chat-keyed row.
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		return s.unsnoozeTxn(ctx, ref)
	})
}

func (s *Store) unsnoozeTxn(ctx context.Context, ref ChatRef) error {
	person, found, err := s.Person(ctx, ref.Network, ref.ChatID)
	if err != nil {
		return err
	}
	if found {
		_, err = s.db.Exec(ctx, "DELETE FROM um_snooze_person WHERE person_id = $1", person)
		return err
	}
	_, err = s.db.Exec(ctx, "DELETE FROM um_snooze WHERE network = $1 AND chat_id = $2", ref.Network, ref.ChatID)
	return err
}

// OrganiseByPerson returns every pin and snooze as it is kept. The people come
// in ID order (pins) and by time (snoozes); the chats by network and chat ID.
func (s *Store) OrganiseByPerson(ctx context.Context) (PersonOrganise, error) {
	var o PersonOrganise
	rows, err := s.db.Query(ctx, "SELECT person_id FROM um_pin_person ORDER BY person_id")
	if o.PinnedPeople, err = dbutil.NewRowIterWithError(rows, dbutil.ScanSingleColumn[int64], err).AsList(); err != nil {
		return PersonOrganise{}, err
	}
	rows, err = s.db.Query(ctx, "SELECT person_id, until_ms, woken FROM um_snooze_person ORDER BY until_ms, person_id")
	if o.SnoozedPeople, err = dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (n PersonSnooze, err error) {
		err = row.Scan(&n.PersonID, &n.UntilMS, &n.Woken)
		return
	}, err).AsList(); err != nil {
		return PersonOrganise{}, err
	}
	rows, err = s.db.Query(ctx, "SELECT network, chat_id FROM um_pin ORDER BY network, chat_id")
	if o.Pinned, err = dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (c ChatRef, err error) {
		err = row.Scan(&c.Network, &c.ChatID)
		return
	}, err).AsList(); err != nil {
		return PersonOrganise{}, err
	}
	rows, err = s.db.Query(ctx, "SELECT network, chat_id, until_ms, woken FROM um_snooze ORDER BY until_ms, network, chat_id")
	if o.Snoozed, err = dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (n Snooze, err error) {
		err = row.Scan(&n.Network, &n.ChatID, &n.UntilMS, &n.Woken)
		return
	}, err).AsList(); err != nil {
		return PersonOrganise{}, err
	}
	return o, nil
}

// pinsAndSnoozesByChat returns every pin and snooze with a row for each chat: a
// person's counts for every chat they have. It is what the app is told and what
// a backup keeps, so a backup does not depend on how the store keys its rows.
// Pins come ordered by network and chat, snoozes the same.
func (s *Store) pinsAndSnoozesByChat(ctx context.Context) (pins []ChatRef, snoozes []SnoozeRow, err error) {
	rows, err := s.db.Query(ctx, "SELECT network, chat_id FROM um_pin")
	if pins, err = dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (c ChatRef, err error) {
		err = row.Scan(&c.Network, &c.ChatID)
		return
	}, err).AsList(); err != nil {
		return nil, nil, err
	}
	rows, err = s.db.Query(ctx, "SELECT l.network, l.chat_id FROM um_pin_person p JOIN um_person_chat l ON l.person_id = p.person_id")
	people, err := dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (c ChatRef, err error) {
		err = row.Scan(&c.Network, &c.ChatID)
		return
	}, err).AsList()
	if err != nil {
		return nil, nil, err
	}
	pins = append(pins, people...)
	rows, err = s.db.Query(ctx, "SELECT network, chat_id, until_ms, woken, reminded FROM um_snooze")
	if snoozes, err = dbutil.NewRowIterWithError(rows, scanSnoozeRow, err).AsList(); err != nil {
		return nil, nil, err
	}
	rows, err = s.db.Query(ctx, `SELECT l.network, l.chat_id, n.until_ms, n.woken, n.reminded
		FROM um_snooze_person n JOIN um_person_chat l ON l.person_id = n.person_id`)
	more, err := dbutil.NewRowIterWithError(rows, scanSnoozeRow, err).AsList()
	if err != nil {
		return nil, nil, err
	}
	snoozes = append(snoozes, more...)
	slices.SortFunc(pins, compareRefs)
	slices.SortFunc(snoozes, func(a, b SnoozeRow) int {
		return compareRefs(ChatRef{a.Network, a.ChatID}, ChatRef{b.Network, b.ChatID})
	})
	return pins, snoozes, nil
}

func scanSnoozeRow(row dbutil.Scannable) (n SnoozeRow, err error) {
	err = row.Scan(&n.Network, &n.ChatID, &n.UntilMS, &n.Woken, &n.Reminded)
	return
}

func compareRefs(a, b ChatRef) int {
	return cmp.Or(cmp.Compare(a.Network, b.Network), cmp.Compare(a.ChatID, b.ChatID))
}

// Organise returns every pin and snooze, a row for each chat.
func (s *Store) Organise(ctx context.Context) (Organise, error) {
	pins, rows, err := s.pinsAndSnoozesByChat(ctx)
	if err != nil {
		return Organise{}, err
	}
	snoozed := make([]Snooze, 0, len(rows))
	for _, n := range rows {
		snoozed = append(snoozed, Snooze{Network: n.Network, ChatID: n.ChatID, UntilMS: n.UntilMS, Woken: n.Woken})
	}
	slices.SortStableFunc(snoozed, func(a, b Snooze) int { return cmp.Compare(a.UntilMS, b.UntilMS) })
	if pins == nil {
		pins = []ChatRef{}
	}
	return Organise{Pinned: pins, Snoozed: snoozed}, nil
}

// WakeDue wakes the chats and people whose time has come and returns, once per
// person, a chat whose reminder was not yet shown. A reminder that was not marked
// by MarkReminded, because the app died first, is returned again.
func (s *Store) WakeDue(ctx context.Context, nowMS int64) (due []ChatRef, err error) {
	type dueAt struct {
		ref ChatRef
		at  int64
	}
	var woken []dueAt
	err = s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		woken = nil
		for _, table := range []string{"um_snooze", "um_snooze_person"} {
			if _, err := s.db.Exec(ctx, "UPDATE "+table+" SET woken = true WHERE NOT woken AND until_ms <= $1", nowMS); err != nil {
				return err
			}
		}
		rows, err := s.db.Query(ctx, "SELECT network, chat_id, until_ms FROM um_snooze WHERE woken AND NOT reminded")
		chats, err := dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (d dueAt, err error) {
			err = row.Scan(&d.ref.Network, &d.ref.ChatID, &d.at)
			return
		}, err).AsList()
		if err != nil {
			return err
		}
		woken = chats
		rows, err = s.db.Query(ctx, "SELECT person_id, until_ms FROM um_snooze_person WHERE woken AND NOT reminded")
		type personDue struct{ person, at int64 }
		people, err := dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (d personDue, err error) {
			err = row.Scan(&d.person, &d.at)
			return
		}, err).AsList()
		if err != nil {
			return err
		}
		for _, p := range people {
			own, err := s.PersonChats(ctx, p.person)
			if err != nil {
				return err
			}
			if len(own) > 0 {
				woken = append(woken, dueAt{own[0], p.at})
			}
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	slices.SortStableFunc(woken, func(a, b dueAt) int {
		return cmp.Or(cmp.Compare(a.at, b.at), compareRefs(a.ref, b.ref))
	})
	for _, w := range woken {
		due = append(due, w.ref)
	}
	return due, nil
}

// MarkReminded records that the reminder of a chat and its person was shown.
func (s *Store) MarkReminded(ctx context.Context, ref ChatRef) error {
	// The person is looked up and the row written in one transaction, so a link between cannot leave a chat-keyed row.
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		return s.markRemindedTxn(ctx, ref)
	})
}

func (s *Store) markRemindedTxn(ctx context.Context, ref ChatRef) error {
	person, found, err := s.Person(ctx, ref.Network, ref.ChatID)
	if err != nil {
		return err
	}
	if found {
		_, err = s.db.Exec(ctx, "UPDATE um_snooze_person SET reminded = true WHERE person_id = $1", person)
		return err
	}
	_, err = s.db.Exec(ctx, "UPDATE um_snooze SET reminded = true WHERE network = $1 AND chat_id = $2", ref.Network, ref.ChatID)
	return err
}

// NextSnoozeMS is when the first chat or person still snoozed wakes.
func (s *Store) NextSnoozeMS(ctx context.Context) (ms int64, found bool, err error) {
	var next *int64
	err = s.db.QueryRow(ctx, `SELECT MIN(until_ms) FROM (
		SELECT until_ms FROM um_snooze WHERE NOT woken UNION ALL SELECT until_ms FROM um_snooze_person WHERE NOT woken)`).Scan(&next)
	if err != nil || next == nil {
		return 0, false, err
	}
	return *next, true, nil
}

// forgetOrganising drops the pin and snooze of a chat that is gone: its own, as a
// chat with no person. A person's go with the person, when its last chat does.
func (s *Store) forgetOrganising(ctx context.Context, network, chatID string) error {
	for _, table := range []string{"um_pin", "um_snooze", "um_folder_chat"} {
		if _, err := s.db.Exec(ctx, "DELETE FROM "+table+" WHERE network = $1 AND chat_id = $2", network, chatID); err != nil {
			return err
		}
	}
	return nil
}

// foldChatOrganising moves the chat's own pin and snooze to its person, which
// has them as of now: linking a chat does this. The person keeps the later snooze.
func (s *Store) foldChatOrganising(ctx context.Context, personID int64, ref ChatRef) error {
	if _, err := s.db.Exec(ctx, `INSERT INTO um_pin_person (person_id)
		SELECT $1 FROM um_pin WHERE network = $2 AND chat_id = $3 ON CONFLICT DO NOTHING`, personID, ref.Network, ref.ChatID); err != nil {
		return err
	}
	if _, err := s.db.Exec(ctx, `INSERT INTO um_snooze_person (person_id, until_ms, woken, reminded)
		SELECT $1, until_ms, woken, reminded FROM um_snooze WHERE network = $2 AND chat_id = $3
		ON CONFLICT (person_id) DO UPDATE SET until_ms = excluded.until_ms, woken = excluded.woken, reminded = excluded.reminded
			WHERE excluded.until_ms > um_snooze_person.until_ms`, personID, ref.Network, ref.ChatID); err != nil {
		return err
	}
	if err := s.foldChatFolders(ctx, personID, ref); err != nil {
		return err
	}
	return s.forgetOrganising(ctx, ref.Network, ref.ChatID)
}

// giveChatOrganising gives the chat, which is leaving the person, the person's
// pin and snooze as its own. A chat taken off a person stays pinned and snoozed.
func (s *Store) giveChatOrganising(ctx context.Context, personID int64, ref ChatRef) error {
	if err := s.giveChatFolders(ctx, personID, ref); err != nil {
		return err
	}
	if _, err := s.db.Exec(ctx, `INSERT INTO um_pin (network, chat_id)
		SELECT $2, $3 FROM um_pin_person WHERE person_id = $1 ON CONFLICT DO NOTHING`, personID, ref.Network, ref.ChatID); err != nil {
		return err
	}
	_, err := s.db.Exec(ctx, `INSERT INTO um_snooze (network, chat_id, until_ms, woken, reminded)
		SELECT $2, $3, until_ms, woken, reminded FROM um_snooze_person WHERE person_id = $1 ON CONFLICT DO NOTHING`,
		personID, ref.Network, ref.ChatID)
	return err
}

// copyPersonOrganising gives person to the pin and snooze of from: a chat split
// off a person is a person that is as pinned and snoozed as before.
func (s *Store) copyPersonOrganising(ctx context.Context, from, to int64) error {
	if _, err := s.db.Exec(ctx, "INSERT INTO um_pin_person (person_id) SELECT $2 FROM um_pin_person WHERE person_id = $1 ON CONFLICT DO NOTHING", from, to); err != nil {
		return err
	}
	_, err := s.db.Exec(ctx, `INSERT INTO um_snooze_person (person_id, until_ms, woken, reminded)
		SELECT $2, until_ms, woken, reminded FROM um_snooze_person WHERE person_id = $1 ON CONFLICT DO NOTHING`, from, to)
	return err
}

// mergeOrganising gives keep the pin of drop, if it has one, and the later of
// the two snoozes with its state: what merging two persons does. The rows of drop
// go when the person does.
func (s *Store) mergeOrganising(ctx context.Context, keep, drop int64) error {
	if err := s.copyPersonOrganising(ctx, drop, keep); err != nil {
		return err
	}
	_, err := s.db.Exec(ctx, `INSERT INTO um_snooze_person (person_id, until_ms, woken, reminded)
		SELECT $1, until_ms, woken, reminded FROM um_snooze_person WHERE person_id = $2
		ON CONFLICT (person_id) DO UPDATE SET until_ms = excluded.until_ms, woken = excluded.woken, reminded = excluded.reminded
			WHERE excluded.until_ms > um_snooze_person.until_ms`, keep, drop)
	return err
}
