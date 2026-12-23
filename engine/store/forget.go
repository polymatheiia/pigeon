package store

import (
	"context"
	"fmt"
	"slices"

	"go.mau.fi/util/dbutil"
)

// ForgetNetwork removes everything kept of a network's chats: who they belong
// to, what was organised and scheduled, and for the network this engine runs the
// chats and messages themselves. It returns the cached files they had. A person
// left without a chat goes too.
//
// The backup is not told: logging out is not deleting, and what was backed up
// stays in the backup.
func (s *Store) ForgetNetwork(ctx context.Context, network string) (paths []string, err error) {
	err = s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		restore, err := s.pauseTombstones(ctx)
		if err != nil {
			return err
		}
		if Local(network) {
			if paths, err = s.forgetChats(ctx); err != nil {
				return err
			}
		}
		for _, query := range []string{
			"DELETE FROM um_scheduled WHERE network = $1",
			"DELETE FROM um_pin WHERE network = $1",
			"DELETE FROM um_snooze WHERE network = $1",
			"DELETE FROM um_folder_chat WHERE network = $1",
			"DELETE FROM um_unlinked WHERE network = $1",
			"DELETE FROM um_dismissed WHERE network_a = $1 OR network_b = $1",
			"UPDATE um_person SET picture_network = '', picture_chat = '' WHERE picture_network = $1",
			"DELETE FROM um_person_chat WHERE network = $1",
		} {
			if _, err := s.db.Exec(ctx, query, network); err != nil {
				return err
			}
		}
		if _, err := s.db.Exec(ctx, "DELETE FROM um_person WHERE id NOT IN (SELECT person_id FROM um_person_chat)"); err != nil {
			return err
		}
		return restore()
	})
	if err != nil {
		return nil, fmt.Errorf("forget the chats of a network: %w", err)
	}
	return paths, nil
}

// forgetChats empties the tables that hold only this engine's own chats.
func (s *Store) forgetChats(ctx context.Context) (paths []string, err error) {
	for _, table := range []string{"um_media", "um_picture"} {
		rows, err := s.db.Query(ctx, "DELETE FROM "+table+" RETURNING path")
		found, err := dbutil.NewRowIterWithError(rows, dbutil.ScanSingleColumn[string], err).AsList()
		if err != nil {
			return nil, err
		}
		paths = append(paths, found...)
	}
	for _, query := range []string{
		"DELETE FROM um_scheduled WHERE chat_id IN (SELECT id FROM um_chat)",
		"DELETE FROM um_reaction",
		"DELETE FROM um_timed",
		"DELETE FROM um_message",
		"DELETE FROM um_call",
		"DELETE FROM um_seen",
		"DELETE FROM um_receipt_owed",
		"DELETE FROM um_chat",
	} {
		if _, err := s.db.Exec(ctx, query); err != nil {
			return nil, err
		}
	}
	return slices.DeleteFunc(paths, func(path string) bool { return path == "" }), nil
}

// pauseTombstones takes the triggers of EnableTombstones away, if they are
// there, until restore is called in the same transaction.
func (s *Store) pauseTombstones(ctx context.Context) (restore func() error, err error) {
	rows, err := s.db.Query(ctx, "SELECT name FROM sqlite_master WHERE type = 'trigger' AND name LIKE 'um\\_backup\\_%' ESCAPE '\\'")
	names, err := dbutil.NewRowIterWithError(rows, dbutil.ScanSingleColumn[string], err).AsList()
	if err != nil {
		return nil, err
	}
	for _, name := range names {
		if _, err := s.db.Exec(ctx, `DROP TRIGGER "`+name+`"`); err != nil {
			return nil, err
		}
	}
	return func() error {
		if len(names) == 0 {
			return nil
		}
		return s.EnableTombstones(ctx)
	}, nil
}

// DropOthers removes every table that is not the store's own: the logins, keys
// and chats that the bridge, its network and its local rooms (um_mx_) keep in
// the same file. They are
// made anew by the bridge's next start.
func (s *Store) DropOthers(ctx context.Context) error {
	// One connection: the setting is its own, and cannot change in a transaction.
	conn, err := s.db.RawDB.Conn(ctx)
	if err != nil {
		return err
	}
	defer conn.Close()
	// With the keys checked, a table could only go after all that point to it.
	if _, err = conn.ExecContext(ctx, "PRAGMA foreign_keys = OFF"); err != nil {
		return err
	}
	defer conn.ExecContext(context.WithoutCancel(ctx), "PRAGMA foreign_keys = ON")
	tx, err := conn.BeginTx(ctx, nil)
	if err != nil {
		return err
	}
	defer tx.Rollback()
	rows, err := tx.QueryContext(ctx, `SELECT type, name FROM sqlite_master
		WHERE type IN ('table', 'view') AND (name NOT LIKE 'um\_%' ESCAPE '\' OR name LIKE 'um\_mx\_%' ESCAPE '\') AND name NOT LIKE 'sqlite\_%' ESCAPE '\'`)
	if err != nil {
		return err
	}
	defer rows.Close()
	var drops []string
	for rows.Next() {
		var kind, name string
		if err = rows.Scan(&kind, &name); err != nil {
			return err
		}
		drops = append(drops, "DROP "+kind+` "`+name+`"`)
	}
	if err = rows.Err(); err != nil {
		return err
	}
	for _, drop := range drops {
		if _, err = tx.ExecContext(ctx, drop); err != nil {
			return fmt.Errorf("%s: %w", drop, err)
		}
	}
	if err = tx.Commit(); err != nil {
		return err
	}
	// The log beside the database still holds the pages as they were.
	_, err = conn.ExecContext(ctx, "PRAGMA wal_checkpoint(TRUNCATE)")
	return err
}
