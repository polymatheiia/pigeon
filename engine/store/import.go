package store

import (
	"context"
	"database/sql"
	"errors"
	"slices"
)

// Import adds what a backup holds and never overwrites: a row the store has
// stays as it is. It is not UpsertMessage with a flag, because a backup is older
// than the store. The exceptions are the few places where the backup knows
// something the store may not: a message unsent in the backup is unsent here
// too, an empty file path or an empty person name or picture is filled.

// LinkGroup is a set of chats the owner put on one person, with the name and
// picture chosen for the person.
type LinkGroup struct {
	Chats      []ChatRef
	Name       string
	PicNetwork string
	PicChat    string
}

// ImportApp is everything a backup keeps besides messages.
type ImportApp struct {
	Chats     []ChatRow
	Groups    []LinkGroup
	Pins      []ChatRef
	Snoozes   []SnoozeRow
	Scheduled []Scheduled
	Folders   []FolderRow
}

// ImportResult counts what an import added, by what is new. Orphaned lists
// cached files the import left without a message: the caller removes them
// once the import has returned without an error.
type ImportResult struct {
	Chats    int
	Folders  int
	Messages int
	Files    int
	Orphaned []string
}

// ImportApp adds the chats, links, pins, snoozes and scheduled messages the
// store does not have, in one transaction. A scheduled message that was being
// sent is added as unknown: it may have gone, so it is never sent again.
func (s *Store) ImportApp(ctx context.Context, app ImportApp) (res ImportResult, err error) {
	// Backups made before SMS was left out hold such entries.
	groups := slices.Clone(app.Groups)
	for i, g := range groups {
		groups[i].Chats = refsWithoutSMS(g.Chats)
		if g.PicNetwork == NetworkSMS {
			groups[i].PicNetwork, groups[i].PicChat = "", ""
		}
	}
	app.Groups = groups
	app.Pins = refsWithoutSMS(app.Pins)
	app.Snoozes = slices.DeleteFunc(slices.Clone(app.Snoozes), func(n SnoozeRow) bool { return n.Network == NetworkSMS })
	app.Scheduled = slices.DeleteFunc(slices.Clone(app.Scheduled), func(m Scheduled) bool { return m.Network == NetworkSMS })
	app.Folders = foldersWithoutSMS(app.Folders)
	err = s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		res = ImportResult{}
		for _, c := range app.Chats {
			out, err := s.db.Exec(ctx, `INSERT INTO um_chat (id, name, preview, network, account_id, is_group, last_activity_ms, folded_name)
				VALUES ($1, $2, '', $3, $4, $5, 0, $6) ON CONFLICT (id) DO NOTHING`, c.ID, c.Name, c.Network, c.AccountID, c.IsGroup, Fold(c.Name))
			if err != nil {
				return err
			}
			if n, _ := out.RowsAffected(); n > 0 {
				res.Chats++
			}
		}
		for _, g := range app.Groups {
			if err := s.importGroup(ctx, g); err != nil {
				return err
			}
		}
		if err := s.importOrganising(ctx, app.Pins, app.Snoozes); err != nil {
			return err
		}
		for _, m := range app.Scheduled {
			state := m.State
			detail, notified := m.Detail, m.Notified
			switch state {
			case StateSending:
				state = StateUnknown
			case StateScheduled:
				// The old phone may still send it: the owner confirms each one.
				state, detail, notified = StateLate, "restored: check before sending", false
			}
			if _, err := s.db.Exec(ctx, `INSERT INTO um_scheduled (`+scheduledColumns+`)
				VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9) ON CONFLICT DO NOTHING`,
				m.ID, m.Network, m.ChatID, m.Body, m.SendAtMS, state, detail, notified, m.CreatedMS); err != nil {
				return err
			}
		}
		for _, f := range app.Folders {
			added, err := s.importFolder(ctx, f)
			if err != nil {
				return err
			}
			if added {
				res.Folders++
			}
		}
		return nil
	})
	if err != nil {
		return ImportResult{}, err
	}
	return res, nil
}

// importFolder adds a folder no folder has the name of, with the people whose chats have a person
// here (the links are restored before this). A folder the owner has by that name is left as it is,
// with its people: a restore adds and never changes. A person is found by any of their chats; a
// chat of the backup that now belongs to another person puts that person in too.
func (s *Store) importFolder(ctx context.Context, f FolderRow) (added bool, err error) {
	id, err := s.CreateFolder(ctx, f.Name, f.Icon, f.Rules)
	switch {
	case errors.Is(err, ErrFolderExists), errors.Is(err, ErrFolderName), errors.Is(err, ErrFolderReserved):
		return false, nil
	case err != nil:
		return false, err
	}
	for _, p := range f.People {
		resolved := false
		for _, c := range p.Chats {
			person, ok, err := s.Person(ctx, c.Network, c.ChatID)
			if err != nil {
				return false, err
			}
			if !ok {
				continue
			}
			resolved = true
			if _, err = s.db.Exec(ctx, `INSERT INTO um_folder_person (folder_id, person_id, excluded) VALUES ($1, $2, $3)
				ON CONFLICT DO NOTHING`, id, person, p.Excluded); err != nil {
				return false, err
			}
		}
		// One chat nobody here has a person for is a group, or a chat that gets a person later:
		// kept by its key. Several are a person we cannot find, and are left out.
		if !resolved && len(p.Chats) == 1 {
			if _, err = s.db.Exec(ctx, `INSERT INTO um_folder_chat (folder_id, network, chat_id, excluded) VALUES ($1, $2, $3, $4)
				ON CONFLICT DO NOTHING`, id, p.Chats[0].Network, p.Chats[0].ChatID, p.Excluded); err != nil {
				return false, err
			}
		}
	}
	return true, nil
}

// importGroup puts the group's chats that have no person on one new person. A
// chat that already belongs to a person keeps it. Where nobody is free, what the
// owner chose carries over to the person of the first chat if it has no choice yet.
func (s *Store) importGroup(ctx context.Context, g LinkGroup) error {
	if len(g.Chats) == 0 {
		return nil
	}
	var free []ChatRef
	for _, c := range g.Chats {
		_, found, err := s.Person(ctx, c.Network, c.ChatID)
		if err != nil {
			return err
		}
		if !found {
			free = append(free, c)
		}
	}
	var person int64
	if len(free) == 0 {
		var found bool
		var err error
		if person, found, err = s.Person(ctx, g.Chats[0].Network, g.Chats[0].ChatID); err != nil || !found {
			return err
		}
	} else {
		var err error
		if person, err = s.newPerson(ctx, free...); err != nil {
			return err
		}
	}
	if g.Name != "" {
		if _, err := s.db.Exec(ctx, "UPDATE um_person SET name = $2 WHERE id = $1 AND name = ''", person, g.Name); err != nil {
			return err
		}
	}
	if g.PicChat != "" {
		if _, err := s.db.Exec(ctx, `UPDATE um_person SET picture_network = $2, picture_chat = $3
			WHERE id = $1 AND picture_chat = ''`, person, g.PicNetwork, g.PicChat); err != nil {
			return err
		}
	}
	return nil
}

// ImportMessages adds the messages of one chat the store does not have, in one
// transaction, with their files, reactions, quotes and marks, and brings the
// chat's preview and last activity up to date. Messages the owner received have
// no status, those the owner wrote are sent: nothing imported is ever sent again.
func (s *Store) ImportMessages(ctx context.Context, chatID string, msgs []MessageRow) (res ImportResult, err error) {
	err = s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		res = ImportResult{}
		inserted := false
		for _, m := range msgs {
			added, orphaned, files, err := s.importMessage(ctx, chatID, m)
			if err != nil {
				return err
			}
			inserted = inserted || added
			if added {
				res.Messages++
			}
			res.Files += files
			res.Orphaned = append(res.Orphaned, orphaned...)
		}
		if inserted {
			return s.refreshPreview(ctx, chatID)
		}
		return nil
	})
	if err != nil {
		return ImportResult{}, err
	}
	return res, nil
}

func (s *Store) importMessage(ctx context.Context, chatID string, m MessageRow) (added bool, orphaned []string, files int, err error) {
	var existedUnsent bool
	existed := true
	if err = s.db.QueryRow(ctx, "SELECT unsent FROM um_message WHERE id = $1", m.ID).Scan(&existedUnsent); err != nil {
		if !errors.Is(err, sql.ErrNoRows) {
			return false, nil, 0, err
		}
		existed = false
	}
	status := ""
	if m.FromMe {
		status = "sent"
	}
	body := m.Body
	if m.Unsent {
		body = ""
	}
	out, err := s.db.Exec(ctx, `INSERT INTO um_message (id, chat_id, sender_id, sender_name, body, status, timestamp_ms, from_me,
			folded, reply_to, reply_gone, edited, unsent)
		VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13) ON CONFLICT (id) DO NOTHING`,
		m.ID, chatID, m.SenderID, m.SenderName, body, status, m.TimestampMS, m.FromMe,
		Fold(body), m.ReplyTo, m.ReplyGone, m.Edited && !m.Unsent, m.Unsent)
	if err != nil {
		return false, nil, 0, err
	}
	if n, _ := out.RowsAffected(); n > 0 {
		added = true
		if m.Timed {
			if err = s.SetTimed(ctx, m.ID, m.ExpiresMS); err != nil {
				return false, nil, 0, err
			}
		}
	}
	if m.Unsent {
		if existed && !existedUnsent {
			paths, _, err := s.MarkUnsent(ctx, m.ID)
			if err != nil {
				return false, nil, 0, err
			}
			orphaned = slices.Clone(paths)
		}
		return added, orphaned, 0, nil
	}
	if existedUnsent {
		// Unsent here: it stays empty, with no file and no reactions.
		return added, nil, 0, nil
	}
	for _, r := range m.Reactions {
		_, err = s.db.Exec(ctx, `INSERT INTO um_reaction (event_id, message_id, chat_id, sender_id, sender_name, emoji, from_me, timestamp_ms)
			SELECT $1, $2, $3, $4, $5, $6, $7, $8 WHERE EXISTS (SELECT 1 FROM um_message WHERE id = $2 AND NOT unsent)
			ON CONFLICT DO NOTHING`, r.EventID, m.ID, chatID, r.SenderID, r.SenderName, r.Emoji, r.FromMe, r.TimestampMS)
		if err != nil {
			return false, nil, 0, err
		}
	}
	if m.Media != nil {
		x := m.Media
		out, err = s.db.Exec(ctx, `INSERT INTO um_media (message_id, kind, name, mime, size, ref, path, used_ms, width, height, duration_ms, folded_name)
			VALUES ($1, $2, $3, $4, $5, NULL, $6, $7, $8, $9, $10, $11) ON CONFLICT (message_id) DO NOTHING`,
			m.ID, x.Kind, x.Name, x.MIME, x.Size, x.Path, m.TimestampMS, x.Width, x.Height, x.DurationMS, Fold(x.Name))
		if err != nil {
			return false, nil, 0, err
		}
		if n, _ := out.RowsAffected(); n > 0 && x.Path != "" {
			files++
		} else if x.Path != "" {
			// The live message has no file: this one fills it. A file it has stays.
			if _, err = s.db.Exec(ctx, "UPDATE um_media SET path = $2 WHERE message_id = $1 AND path = ''", m.ID, x.Path); err != nil {
				return false, nil, 0, err
			}
		}
	}
	return added, orphaned, files, nil
}

// importOrganising adds the pins and snoozes the store does not have. A backup keeps them
// for each chat, as every build did before they went by person: a chat that has a person
// (the links are restored before this) pins the person, and of the snoozes of one person
// the latest counts, as in the migration. A chat with none keeps its own row. A person
// that is already pinned or snoozed keeps what it has.
func (s *Store) importOrganising(ctx context.Context, pins []ChatRef, snoozes []SnoozeRow) error {
	for _, p := range pins {
		if err := s.Pin(ctx, p, true); err != nil {
			return err
		}
	}
	best := map[int64]SnoozeRow{}
	var order []int64
	for _, n := range snoozes {
		person, found, err := s.Person(ctx, n.Network, n.ChatID)
		if err != nil {
			return err
		}
		if !found {
			if _, err := s.db.Exec(ctx, `INSERT INTO um_snooze (network, chat_id, until_ms, woken, reminded) VALUES ($1, $2, $3, $4, $5)
				ON CONFLICT DO NOTHING`, n.Network, n.ChatID, n.UntilMS, n.Woken, n.Reminded); err != nil {
				return err
			}
			continue
		}
		prior, seen := best[person]
		if !seen {
			order = append(order, person)
		}
		if !seen || n.UntilMS > prior.UntilMS || n.UntilMS == prior.UntilMS && (n.Woken && !prior.Woken || n.Woken == prior.Woken && n.Reminded && !prior.Reminded) {
			best[person] = n
		}
	}
	for _, person := range order {
		n := best[person]
		if _, err := s.db.Exec(ctx, `INSERT INTO um_snooze_person (person_id, until_ms, woken, reminded) VALUES ($1, $2, $3, $4)
			ON CONFLICT DO NOTHING`, person, n.UntilMS, n.Woken, n.Reminded); err != nil {
			return err
		}
	}
	return nil
}
