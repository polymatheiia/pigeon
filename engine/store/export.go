package store

import (
	"context"
	"slices"
	"time"

	"go.mau.fi/util/dbutil"
)

// The rows below are what a backup carries out of the store and back in. They
// are plain values with no schema in them: the store decides which rows are
// backed up and how they are written back.

// ChatRow is a chat as a backup keeps it: no preview, unread mark or request flag.
type ChatRow struct {
	ID        string
	Name      string
	Network   string
	AccountID string
	IsGroup   bool
}

// MediaRow is a message's file. Path is the cached file, "" if it is not here.
type MediaRow struct {
	Kind       string
	Name       string
	MIME       string
	Size       int64
	Width      int
	Height     int
	DurationMS int64
	Path       string
}

type ReactionRow struct {
	EventID     string
	SenderID    string
	SenderName  string
	Emoji       string
	FromMe      bool
	TimestampMS int64
}

// MessageRow is a message with what the owner sees besides its text. An unsent
// message has no body, file or reactions.
type MessageRow struct {
	ChatID      string
	ID          string
	SenderID    string
	SenderName  string
	Body        string
	TimestampMS int64
	FromMe      bool
	ReplyTo     string
	ReplyGone   bool
	Edited      bool
	Unsent      bool
	// Timed is a message that disappears, at ExpiresMS or, with 0, at a time not known yet.
	Timed     bool
	ExpiresMS int64
	Media     *MediaRow
	Reactions []ReactionRow
}

// LinkRow puts a chat on a person. Person is the store's ID of the person,
// the same on every row of a group of chats; Name and the picture are what the
// owner chose for that person.
type LinkRow struct {
	Network    string
	ChatID     string
	Person     int64
	Name       string
	PicNetwork string
	PicChat    string
}

type SnoozeRow struct {
	Network  string
	ChatID   string
	UntilMS  int64
	Woken    bool
	Reminded bool
}

// AppRows is everything a backup keeps besides messages.
type AppRows struct {
	Chats     []ChatRow
	Links     []LinkRow
	Pins      []ChatRef
	Snoozes   []SnoozeRow
	Scheduled []Scheduled
	Folders   []FolderRow
}

// FolderRow is a folder as a backup keeps it, in the order of the tabs. A person is written as their
// chats, never by the store's ID, which is another on another phone.
type FolderRow struct {
	Name   string
	Icon   string
	Rules  FolderRules
	People []FolderPersonRow
}

// FolderPersonRow is a person added to a folder by hand, or, if Excluded, taken out of it.
type FolderPersonRow struct {
	Chats    []ChatRef
	Excluded bool
}

// ExportApp returns the chats (message requests are left out, they are not the
// owner's yet), their links, and the pins, snoozes and scheduled messages.
func (s *Store) ExportApp(ctx context.Context) (AppRows, error) {
	var app AppRows
	rows, err := s.db.Query(ctx, "SELECT id, name, network, account_id, is_group FROM um_chat WHERE NOT request ORDER BY id")
	if app.Chats, err = dbutil.NewRowIterWithError(rows, func(r dbutil.Scannable) (c ChatRow, err error) {
		err = r.Scan(&c.ID, &c.Name, &c.Network, &c.AccountID, &c.IsGroup)
		return
	}, err).AsList(); err != nil {
		return AppRows{}, err
	}
	rows, err = s.db.Query(ctx, `
		SELECT l.network, l.chat_id, l.person_id, p.name, p.picture_network, p.picture_chat
		FROM um_person_chat l JOIN um_person p ON p.id = l.person_id
		WHERE NOT EXISTS (SELECT 1 FROM um_chat WHERE id = l.chat_id AND request)
		ORDER BY l.person_id, l.network, l.chat_id`)
	if app.Links, err = dbutil.NewRowIterWithError(rows, func(r dbutil.Scannable) (l LinkRow, err error) {
		err = r.Scan(&l.Network, &l.ChatID, &l.Person, &l.Name, &l.PicNetwork, &l.PicChat)
		return
	}, err).AsList(); err != nil {
		return AppRows{}, err
	}
	if app.Pins, app.Snoozes, err = s.pinsAndSnoozesByChat(ctx); err != nil {
		return AppRows{}, err
	}
	rows, err = s.db.Query(ctx, "SELECT "+scheduledColumns+" FROM um_scheduled ORDER BY id")
	if app.Scheduled, err = dbutil.NewRowIterWithError(rows, scanScheduled, err).AsList(); err != nil {
		return AppRows{}, err
	}
	if app.Folders, err = s.exportFolders(ctx); err != nil {
		return AppRows{}, err
	}
	app.Links = slices.DeleteFunc(app.Links, func(l LinkRow) bool { return l.Network == NetworkSMS })
	for i, l := range app.Links {
		if l.PicNetwork == NetworkSMS {
			app.Links[i].PicNetwork, app.Links[i].PicChat = "", ""
		}
	}
	app.Pins = refsWithoutSMS(app.Pins)
	app.Snoozes = slices.DeleteFunc(app.Snoozes, func(n SnoozeRow) bool { return n.Network == NetworkSMS })
	app.Scheduled = slices.DeleteFunc(app.Scheduled, func(m Scheduled) bool { return m.Network == NetworkSMS })
	app.Folders = foldersWithoutSMS(app.Folders)
	return app, nil
}

// exportFolders writes each folder with its by-hand people as the chats a backup keeps of them.
func (s *Store) exportFolders(ctx context.Context) ([]FolderRow, error) {
	all, err := s.Folders(ctx)
	if err != nil || len(all) == 0 {
		return nil, err
	}
	hand, err := s.FolderMembers(ctx)
	if err != nil {
		return nil, err
	}
	rows, err := s.db.Query(ctx, `
		SELECT l.person_id, l.network, l.chat_id FROM um_person_chat l
		WHERE NOT EXISTS (SELECT 1 FROM um_chat WHERE id = l.chat_id AND request)
		ORDER BY l.person_id, l.network, l.chat_id`)
	type personChat struct {
		person int64
		ref    ChatRef
	}
	chats, err := dbutil.NewRowIterWithError(rows, func(r dbutil.Scannable) (c personChat, err error) {
		err = r.Scan(&c.person, &c.ref.Network, &c.ref.ChatID)
		return
	}, err).AsList()
	if err != nil {
		return nil, err
	}
	byPerson := map[int64][]ChatRef{}
	for _, c := range chats {
		byPerson[c.person] = append(byPerson[c.person], c.ref)
	}
	out := make([]FolderRow, 0, len(all))
	index := map[int64]int{}
	for _, f := range all {
		index[f.ID] = len(out)
		out = append(out, FolderRow{Name: f.Name, Icon: f.Icon, Rules: f.Rules})
	}
	for _, m := range hand {
		if refs := byPerson[m.PersonID]; len(refs) > 0 {
			row := &out[index[m.FolderID]]
			row.People = append(row.People, FolderPersonRow{Chats: refs, Excluded: m.Excluded})
		}
	}
	// A chat with no person is written as an entry of one chat, as a person with one chat is.
	byChat, err := s.db.Query(ctx, `
		SELECT f.folder_id, f.network, f.chat_id, f.excluded FROM um_folder_chat f
		WHERE NOT EXISTS (SELECT 1 FROM um_chat WHERE id = f.chat_id AND request)
		ORDER BY f.folder_id, f.network, f.chat_id`)
	chatRows, err := dbutil.NewRowIterWithError(byChat, func(r dbutil.Scannable) (m FolderChatMember, err error) {
		err = r.Scan(&m.FolderID, &m.Chat.Network, &m.Chat.ChatID, &m.Excluded)
		return
	}, err).AsList()
	if err != nil {
		return nil, err
	}
	for _, m := range chatRows {
		row := &out[index[m.FolderID]]
		row.People = append(row.People, FolderPersonRow{Chats: []ChatRef{m.Chat}, Excluded: m.Excluded})
	}
	return out, nil
}

// ExportMessages calls fn with every message a backup keeps, by chat, then
// time, then ID: those of chats that are not message requests, leaving out what
// was never sent or may not have been (pending, failed or unknown), and notices. It stops at
// the first error fn returns. fn must not use the store.
func (s *Store) ExportMessages(ctx context.Context, fn func(MessageRow) error) error {
	reactions, err := s.exportReactions(ctx, "", "")
	if err != nil {
		return err
	}
	return s.exportRows(ctx, "", nil, reactions, fn)
}

// ChatMonth names the messages of one chat in one UTC month, "2006-01".
type ChatMonth struct{ ChatID, Month string }

// ExportMonths lists the chat-months ExportMessages would cover, in order.
func (s *Store) ExportMonths(ctx context.Context) ([]ChatMonth, error) {
	rows, err := s.db.Query(ctx, `
		SELECT DISTINCT m.chat_id, strftime('%Y-%m', m.timestamp_ms / 1000, 'unixepoch') AS month
		FROM um_message m
		JOIN um_chat c ON c.id = m.chat_id AND NOT c.request
		WHERE m.status NOT IN ('pending', 'failed', 'unknown') AND m.notice = ''
		ORDER BY m.chat_id, month`)
	return dbutil.NewRowIterWithError(rows, func(r dbutil.Scannable) (cm ChatMonth, err error) {
		err = r.Scan(&cm.ChatID, &cm.Month)
		return
	}, err).AsList()
}

// ExportMonth is ExportMessages for one chat-month, so that a backup holds one
// piece's messages at a time. fn must not use the store.
func (s *Store) ExportMonth(ctx context.Context, cm ChatMonth, fn func(MessageRow) error) error {
	from, err := time.Parse("2006-01", cm.Month)
	if err != nil {
		return err
	}
	fromMS, toMS := from.UnixMilli(), from.AddDate(0, 1, 0).UnixMilli()
	reactions, err := s.exportReactions(ctx, cm.ChatID, "AND m.timestamp_ms >= $2 AND m.timestamp_ms < $3", fromMS, toMS)
	if err != nil {
		return err
	}
	return s.exportRows(ctx, "AND m.chat_id = $1 AND m.timestamp_ms >= $2 AND m.timestamp_ms < $3", []any{cm.ChatID, fromMS, toMS}, reactions, fn)
}

func (s *Store) exportRows(ctx context.Context, where string, args []any, reactions map[string][]ReactionRow, fn func(MessageRow) error) error {
	rows, err := s.db.Query(ctx, `
		SELECT m.chat_id, m.id, m.sender_id, m.sender_name, m.body, m.timestamp_ms, m.from_me,
			m.reply_to, m.reply_gone, m.edited, m.unsent, t.message_id IS NOT NULL, COALESCE(t.expires_ms, 0),
			x.message_id IS NOT NULL, COALESCE(x.kind, ''), COALESCE(x.name, ''), COALESCE(x.mime, ''),
			COALESCE(x.size, 0), COALESCE(x.width, 0), COALESCE(x.height, 0), COALESCE(x.duration_ms, 0), COALESCE(x.path, '')
		FROM um_message m
		JOIN um_chat c ON c.id = m.chat_id AND NOT c.request
		LEFT JOIN um_media x ON x.message_id = m.id
		LEFT JOIN um_timed t ON t.message_id = m.id
		WHERE m.status NOT IN ('pending', 'failed', 'unknown') AND m.notice = '' `+where+`
		ORDER BY m.chat_id, m.timestamp_ms, m.id`, args...)
	if err != nil {
		return err
	}
	defer rows.Close()
	for rows.Next() {
		var m MessageRow
		var media MediaRow
		var has bool
		if err = rows.Scan(&m.ChatID, &m.ID, &m.SenderID, &m.SenderName, &m.Body, &m.TimestampMS, &m.FromMe,
			&m.ReplyTo, &m.ReplyGone, &m.Edited, &m.Unsent, &m.Timed, &m.ExpiresMS,
			&has, &media.Kind, &media.Name, &media.MIME, &media.Size, &media.Width, &media.Height, &media.DurationMS, &media.Path); err != nil {
			return err
		}
		if has {
			m.Media = &media
		}
		if !m.Unsent {
			m.Reactions = reactions[m.ID]
		}
		if err = fn(m); err != nil {
			return err
		}
	}
	return rows.Err()
}

// exportReactions returns the reactions by message: all of them for chatID "",
// else those of the chat's messages that match where (placeholders $2, $3).
func (s *Store) exportReactions(ctx context.Context, chatID, where string, args ...any) (map[string][]ReactionRow, error) {
	q := `SELECT r.message_id, r.event_id, r.sender_id, r.sender_name, r.emoji, r.from_me, r.timestamp_ms
		FROM um_reaction r`
	var qargs []any
	if chatID != "" {
		q += ` JOIN um_message m ON m.id = r.message_id WHERE r.chat_id = $1 ` + where
		qargs = append([]any{chatID}, args...)
	}
	rows, err := s.db.Query(ctx, q+` ORDER BY r.timestamp_ms, r.event_id`, qargs...)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	by := map[string][]ReactionRow{}
	for rows.Next() {
		var id string
		var r ReactionRow
		if err = rows.Scan(&id, &r.EventID, &r.SenderID, &r.SenderName, &r.Emoji, &r.FromMe, &r.TimestampMS); err != nil {
			return nil, err
		}
		by[id] = append(by[id], r)
	}
	return by, rows.Err()
}
