// Package store keeps the chats and messages the app shows.
package store

import (
	"context"
	"database/sql"
	"embed"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"slices"
	"sync/atomic"

	"go.mau.fi/util/dbutil"

	"pigeon/engine/sealed"
)

// NetworkMessenger is the network of every chat in this store's person links.
// It is not Chat.Network, which holds the bridge's protocol ID.
const NetworkMessenger = "messenger"

// Local says whether a chat of the network lives in this engine, as against one
// the app keeps on its own.
func Local(network string) bool {
	return network == NetworkMessenger
}

type Chat struct {
	ID             string `json:"id"`
	Name           string `json:"name"`
	Preview        string `json:"preview"`
	Network        string `json:"network"`
	AccountID      string `json:"accountID"`
	IsGroup        bool   `json:"isGroup"`
	LastActivityMS int64  `json:"lastActivityMS"`
	Unread         bool   `json:"unread"`
	Muted          bool   `json:"muted"` // never stored: the engine asks the network's record
	Request        bool   `json:"request"`
	// Encrypted is a chat only its members can read, not the network. Never stored, like Muted.
	Encrypted bool `json:"encrypted"`
}

// Media is the file a message carries.
type Media struct {
	Kind string `json:"kind"` // photo, video, voice, audio or file
	Name string `json:"name"`
	MIME string `json:"mime"`
	Size int64  `json:"size"`
	Ref  []byte `json:"-"`    // network media ID; empty for a file we sent
	Path string `json:"path"` // cached file, "" if not fetched
	MediaInfo
}

// MediaInfo is how large a picture is and how long a recording runs. Zero means
// unknown.
type MediaInfo struct {
	Width      int   `json:"width"`
	Height     int   `json:"height"`
	DurationMS int64 `json:"durationMS"`
}

// Call marks a message as a call in the thread. The text of the message is the line the network gave.
type Call struct {
	Video  bool `json:"video,omitempty"`
	Missed bool `json:"missed,omitempty"`
	// Incoming is a call that rings or rang and is not known to be over.
	Incoming bool `json:"incoming,omitempty"`
	// Declined is a call the owner turned down from here.
	Declined   bool  `json:"declined,omitempty"`
	DurationMS int64 `json:"durationMS,omitempty"`
}

// NoticeKeyChanged is a notice that the encryption key of the other person changed.
const NoticeKeyChanged = "key-changed"

type Message struct {
	ID          string `json:"id"`
	ChatID      string `json:"chatID"`
	SenderID    string `json:"senderID"`
	SenderName  string `json:"senderName"`
	Body        string `json:"body"`
	Status      string `json:"status"`
	TimestampMS int64  `json:"timestampMS"`
	FromMe      bool   `json:"fromMe"`
	Media       *Media `json:"media,omitempty"` // nil for text
	Call        *Call  `json:"call,omitempty"`  // nil unless the message is a call
	// Notice is set on a line the app itself put in the thread, which nobody wrote.
	// It is nothing to read or answer, and it is not in the backup.
	Notice string `json:"notice,omitempty"`

	// Edited and Unsent are read with the message. ReplyToID and ReplyGone are
	// what is stored of a quote; Annotate turns them into ReplyTo.
	Edited    bool   `json:"edited,omitempty"`
	Unsent    bool   `json:"unsent,omitempty"`
	ReplyToID string `json:"-"`
	ReplyGone bool   `json:"-"`

	// The facts below are filled in by Annotate.
	Reactions []MessageReaction `json:"reactions,omitempty"`
	ReplyTo   *Quote            `json:"replyTo,omitempty"`
	Actions   *Allowed          `json:"actions,omitempty"`
}

//go:embed *.sql
var upgradeFiles embed.FS

var upgrades = dbutil.BuildUpgradeTable().WithFS(upgradeFiles).Finish()

type Store struct {
	db        *dbutil.Database
	overLimit atomic.Int64 // bytes the media cache was over its limit after the last EvictMedia
	files     *sealed.Box
}

// SetFiles gives the store the box that the files its paths name are sealed in.
// Call it before anything else uses the store.
func (s *Store) SetFiles(box *sealed.Box) { s.files = box }

// Files opens and seals the files that the store's paths name. Nil, which only
// reads plain files, until SetFiles.
func (s *Store) Files() *sealed.Box { return s.files }

// CacheOverLimit is how far over its limit the media cache stayed after the last
// EvictMedia: what is left cannot be evicted (files of unsent or failed messages,
// and files with no network reference, which hold the only copy).
func (s *Store) CacheOverLimit() int64 { return s.overLimit.Load() }

// Open creates or upgrades the um_ tables. They have their own version table
// because bridgev2 replaces the upgrade table on the shared handle.
func Open(ctx context.Context, db *dbutil.Database) (*Store, error) {
	child := db.Child("um_version", upgrades, dbutil.NoopLogger)
	if err := child.Upgrade(ctx); err != nil {
		return nil, fmt.Errorf("upgrade store: %w", err)
	}
	s := &Store{db: child}
	// A send that was in flight when the process died may or may not have arrived.
	if _, err := s.SettlePending(ctx); err != nil {
		return nil, fmt.Errorf("settle pending messages: %w", err)
	}
	if err := s.settleScheduled(ctx); err != nil {
		return nil, err
	}
	if err := s.foldStored(ctx); err != nil {
		return nil, fmt.Errorf("index stored text: %w", err)
	}
	return s, nil
}

// DB is the handle shared with whoever keeps more tables in the same database.
func (s *Store) DB() *dbutil.Database {
	return s.db
}

// UpsertChat adds or updates a chat. Blank fields and older previews never
// overwrite what is already stored, and unread and request are never written.
// Every chat that is not a group gets a person of its own.
func (s *Store) UpsertChat(ctx context.Context, c Chat) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		if err := s.writeChat(ctx, c); err != nil {
			return err
		}
		return s.syncPerson(ctx, c.ID, c.IsGroup)
	})
}

func (s *Store) writeChat(ctx context.Context, c Chat) error {
	_, err := s.db.Exec(ctx, `
		INSERT INTO um_chat (id, name, preview, network, account_id, is_group, last_activity_ms, folded_name)
		VALUES ($1, $2, $3, $4, $5, $6, $7, $8)
		ON CONFLICT (id) DO UPDATE SET
			name = CASE WHEN excluded.name = '' THEN um_chat.name ELSE excluded.name END,
			folded_name = CASE WHEN excluded.name = '' THEN um_chat.folded_name ELSE excluded.folded_name END,
			preview = CASE
				WHEN excluded.preview = '' OR excluded.last_activity_ms < um_chat.last_activity_ms
				THEN um_chat.preview ELSE excluded.preview END,
			network = CASE WHEN excluded.network = '' THEN um_chat.network ELSE excluded.network END,
			account_id = CASE WHEN excluded.account_id = '' THEN um_chat.account_id ELSE excluded.account_id END,
			is_group = excluded.is_group,
			last_activity_ms = MAX(um_chat.last_activity_ms, excluded.last_activity_ms)
	`, c.ID, c.Name, c.Preview, c.Network, c.AccountID, c.IsGroup, c.LastActivityMS, Fold(c.Name))
	return err
}

func (s *Store) syncPerson(ctx context.Context, chatID string, isGroup bool) error {
	_, found, err := s.Person(ctx, NetworkMessenger, chatID)
	if err != nil || found != isGroup {
		return err
	}
	if isGroup {
		return s.unlinkPerson(ctx, chatID, true)
	}
	_, err = s.newPerson(ctx, ChatRef{NetworkMessenger, chatID})
	return err
}

// unlinkPerson removes the chat from its person, and the person if that was
// their last chat. A chat that is now a group keeps the person's pin and snooze.
func (s *Store) unlinkPerson(ctx context.Context, chatID string, keep bool) error {
	if person, found, err := s.Person(ctx, NetworkMessenger, chatID); err != nil {
		return err
	} else if found && keep {
		if err = s.giveChatOrganising(ctx, person, ChatRef{NetworkMessenger, chatID}); err != nil {
			return err
		}
	}
	_, err := s.db.Exec(ctx, "DELETE FROM um_person_chat WHERE network = $1 AND chat_id = $2", NetworkMessenger, chatID)
	if err != nil {
		return err
	}
	_, err = s.db.Exec(ctx, "DELETE FROM um_person WHERE id NOT IN (SELECT person_id FROM um_person_chat)")
	return err
}

// Person returns who a chat belongs to. Group chats belong to nobody.
func (s *Store) Person(ctx context.Context, network, chatID string) (personID int64, found bool, err error) {
	err = s.db.QueryRow(ctx, "SELECT person_id FROM um_person_chat WHERE network = $1 AND chat_id = $2",
		network, chatID).Scan(&personID)
	if errors.Is(err, sql.ErrNoRows) {
		return 0, false, nil
	}
	return personID, err == nil, err
}

const chatColumns = "id, name, preview, network, account_id, is_group, last_activity_ms, unread, request"

func scanChat(row dbutil.Scannable) (c Chat, err error) {
	err = row.Scan(&c.ID, &c.Name, &c.Preview, &c.Network, &c.AccountID, &c.IsGroup, &c.LastActivityMS,
		&c.Unread, &c.Request)
	return
}

// Chat returns one chat.
func (s *Store) Chat(ctx context.Context, chatID string) (c Chat, found bool, err error) {
	c, err = scanChat(s.db.QueryRow(ctx, "SELECT "+chatColumns+" FROM um_chat WHERE id = $1", chatID))
	if errors.Is(err, sql.ErrNoRows) {
		return Chat{}, false, nil
	}
	return c, err == nil, err
}

// SetUnread reports whether the chat's unread mark was different before.
func (s *Store) SetUnread(ctx context.Context, chatID string, unread bool) (changed bool, err error) {
	return s.changedOne(ctx, "UPDATE um_chat SET unread = $2 WHERE id = $1 AND unread <> $2", chatID, unread)
}

// NewestIncomingID is the ID of the newest message the owner did not write, or ""
// when the chat has none.
func (s *Store) NewestIncomingID(ctx context.Context, chatID string) (id string, err error) {
	err = s.db.QueryRow(ctx, "SELECT id FROM um_message WHERE chat_id = $1 AND NOT from_me AND notice = '' ORDER BY timestamp_ms DESC, id DESC LIMIT 1", chatID).Scan(&id)
	if errors.Is(err, sql.ErrNoRows) {
		return "", nil
	}
	return id, err
}

// UnseenFloorMS is the time of the oldest incoming message that the owner can
// not have seen yet in an unread chat: the oldest one that came after the
// newest message of the owner's own, leaving out the message skipID. ok is false
// when there is none.
func (s *Store) UnseenFloorMS(ctx context.Context, chatID, skipID string) (ms int64, ok bool, err error) {
	var floor sql.NullInt64
	err = s.db.QueryRow(ctx, `
		SELECT MIN(timestamp_ms) FROM um_message
		WHERE chat_id = $1 AND NOT from_me AND notice = '' AND timestamp_ms > COALESCE(
			(SELECT MAX(timestamp_ms) FROM um_message WHERE chat_id = $1 AND from_me AND id <> $2), 0)`,
		chatID, skipID).Scan(&floor)
	return floor.Int64, floor.Valid, err
}

// MarkReadUpTo clears unread only if no incoming message is newer than
// messageID. An unknown messageID changes nothing.
func (s *Store) MarkReadUpTo(ctx context.Context, chatID, messageID string) (changed bool, err error) {
	return s.changedOne(ctx, `
		UPDATE um_chat SET unread = false WHERE id = $1 AND unread AND EXISTS (
			SELECT 1 FROM um_message seen WHERE seen.id = $2 AND seen.chat_id = $1 AND NOT EXISTS (
				SELECT 1 FROM um_message newer
				WHERE newer.chat_id = $1 AND NOT newer.from_me AND newer.notice = '' AND newer.timestamp_ms > seen.timestamp_ms))
	`, chatID, messageID)
}

func (s *Store) changedOne(ctx context.Context, query string, args ...any) (bool, error) {
	result, err := s.db.Exec(ctx, query, args...)
	if err != nil {
		return false, err
	}
	rows, err := result.RowsAffected()
	return rows > 0, err
}

func (s *Store) SetRequest(ctx context.Context, chatID string, request bool) error {
	_, err := s.db.Exec(ctx, "UPDATE um_chat SET request = $2 WHERE id = $1", chatID, request)
	return err
}

// HasOwnMessage says whether the owner has a message in the chat.
func (s *Store) HasOwnMessage(ctx context.Context, chatID string) (has bool, err error) {
	err = s.db.QueryRow(ctx, "SELECT EXISTS (SELECT 1 FROM um_message WHERE chat_id = $1 AND from_me)", chatID).Scan(&has)
	return
}

// DeleteChat removes the chat, its messages and its person link, and returns
// the cached files its messages had.
func (s *Store) DeleteChat(ctx context.Context, chatID string) (paths []string, err error) {
	err = s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		paths, err = s.deleteMedia(ctx,
			"message_id IN (SELECT id FROM um_message WHERE chat_id = $1)", chatID)
		if err != nil {
			return err
		}
		var picture []string
		picture, err = s.deletePicture(ctx, chatID)
		if err != nil {
			return err
		}
		paths = append(paths, picture...)
		for _, query := range []string{
			"DELETE FROM um_reaction WHERE chat_id = $1",
			"DELETE FROM um_message WHERE chat_id = $1",
			"DELETE FROM um_chat WHERE id = $1",
			"DELETE FROM um_seen WHERE chat_id = $1",
		} {
			if _, err := s.db.Exec(ctx, query, chatID); err != nil {
				return err
			}
		}
		if err = s.forgetOrganising(ctx, NetworkMessenger, chatID); err != nil {
			return err
		}
		if _, err = s.db.Exec(ctx, "DELETE FROM um_scheduled WHERE chat_id = $1", chatID); err != nil {
			return err
		}
		return s.unlinkPerson(ctx, chatID, false)
	})
	if err != nil {
		return nil, err
	}
	return paths, nil
}

// deleteMedia removes the media rows matching where and returns their cached files.
func (s *Store) deleteMedia(ctx context.Context, where, arg string) ([]string, error) {
	rows, err := s.db.Query(ctx, "DELETE FROM um_media WHERE "+where+" RETURNING path", arg)
	paths, err := dbutil.NewRowIterWithError(rows, dbutil.ScanSingleColumn[string], err).AsList()
	return slices.DeleteFunc(paths, func(path string) bool { return path == "" }), err
}

// Chats returns all chats, newest first.
func (s *Store) Chats(ctx context.Context) ([]Chat, error) {
	rows, err := s.db.Query(ctx, `
		SELECT `+chatColumns+`
		FROM um_chat ORDER BY last_activity_ms DESC, id
	`)
	return dbutil.NewRowIterWithError(rows, scanChat, err).AsList()
}

// UpsertMessage stores a message, creating its chat if needed, and reports
// whether it was not stored before. An empty status keeps the stored one.
func (s *Store) UpsertMessage(ctx context.Context, m Message) (inserted bool, err error) {
	err = s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		// An unsent message stays empty: a late copy does not bring it back.
		var unsent bool
		err := s.db.QueryRow(ctx, "SELECT unsent FROM um_message WHERE id = $1", m.ID).Scan(&unsent)
		if errors.Is(err, sql.ErrNoRows) {
			inserted = true
		} else if err != nil {
			return err
		}
		folded := Fold(m.Body)
		if m.Notice != "" {
			folded = "" // search looks for what people wrote
		}
		_, err = s.db.Exec(ctx, `
			INSERT INTO um_message (id, chat_id, sender_id, sender_name, body, status, timestamp_ms, from_me, folded, notice)
			VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10)
			ON CONFLICT (id) DO UPDATE SET
				chat_id = excluded.chat_id,
				sender_id = excluded.sender_id,
				sender_name = excluded.sender_name,
				body = CASE WHEN um_message.unsent THEN '' ELSE excluded.body END,
				folded = CASE WHEN um_message.unsent THEN '' ELSE excluded.folded END,
				status = CASE WHEN excluded.status = '' THEN um_message.status ELSE excluded.status END,
				timestamp_ms = excluded.timestamp_ms,
				from_me = excluded.from_me
		`, m.ID, m.ChatID, m.SenderID, m.SenderName, m.Body, m.Status, m.TimestampMS, m.FromMe, folded, m.Notice)
		if err != nil {
			return err
		}
		if m.Media != nil && !unsent {
			if err = s.writeMedia(ctx, m); err != nil {
				return err
			}
		}
		if m.Call != nil {
			_, err = s.db.Exec(ctx, `
				INSERT INTO um_call (call_msg, call_video, call_missed, call_incoming, call_declined, call_duration_ms) VALUES ($1, $2, $3, $4, $5, $6)
				ON CONFLICT (call_msg) DO UPDATE SET call_video = excluded.call_video, call_missed = excluded.call_missed,
					call_incoming = excluded.call_incoming, call_declined = excluded.call_declined, call_duration_ms = excluded.call_duration_ms
			`, m.ID, m.Call.Video, m.Call.Missed, m.Call.Incoming, m.Call.Declined, m.Call.DurationMS)
			if err != nil {
				return err
			}
		}
		// Only create a missing chat: UpsertChat would reset is_group.
		_, err = s.db.Exec(ctx, `
			INSERT INTO um_chat (id, name, preview, network, account_id, is_group, last_activity_ms, folded_name)
			VALUES ($1, '', '', '', '', false, 0, '') ON CONFLICT (id) DO NOTHING
		`, m.ChatID)
		if err != nil {
			return err
		}
		return s.refreshPreview(ctx, m.ChatID)
	})
	return inserted && err == nil, err
}

// writeMedia keeps the stored reference, cached file, dimensions and duration
// when the new delivery has none. While a file is cached, its size stays the stored one, unless the
// delivery brings another file and its size.
func (s *Store) writeMedia(ctx context.Context, m Message) error {
	_, err := s.db.Exec(ctx, `
		INSERT INTO um_media (message_id, kind, name, mime, size, ref, path, used_ms, width, height, duration_ms, folded_name)
		VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12)
		ON CONFLICT (message_id) DO UPDATE SET
			kind = excluded.kind,
			name = excluded.name,
			folded_name = excluded.folded_name,
			mime = excluded.mime,
			size = CASE WHEN um_media.path <> '' AND (excluded.path IN ('', um_media.path) OR excluded.size = 0)
				THEN um_media.size ELSE excluded.size END,
			ref = COALESCE(excluded.ref, um_media.ref),
			path = CASE WHEN excluded.path = '' THEN um_media.path ELSE excluded.path END,
			used_ms = CASE WHEN excluded.path IN ('', um_media.path) THEN um_media.used_ms ELSE excluded.used_ms END,
			width = CASE WHEN excluded.width = 0 THEN um_media.width ELSE excluded.width END,
			height = CASE WHEN excluded.height = 0 THEN um_media.height ELSE excluded.height END,
			duration_ms = CASE WHEN excluded.duration_ms = 0 THEN um_media.duration_ms ELSE excluded.duration_ms END
	`, m.ID, m.Media.Kind, m.Media.Name, m.Media.MIME, m.Media.Size, m.Media.Ref, m.Media.Path, m.TimestampMS,
		m.Media.Width, m.Media.Height, m.Media.DurationMS, Fold(m.Media.Name))
	return err
}

// AddMedia records the file of a stored message that has none, such as one
// decrypted after it was stored as a notice. It replaces nothing.
func (s *Store) AddMedia(ctx context.Context, messageID string, media Media) error {
	_, err := s.db.Exec(ctx, `
		INSERT INTO um_media (message_id, kind, name, mime, size, ref, path, used_ms, width, height, duration_ms, folded_name)
		SELECT id, $2, $3, $4, $5, $6, '', timestamp_ms, $7, $8, $9, $10 FROM um_message WHERE id = $1
		ON CONFLICT (message_id) DO NOTHING
	`, messageID, media.Kind, media.Name, media.MIME, media.Size, media.Ref, media.Width, media.Height, media.DurationMS,
		Fold(media.Name))
	return err
}

// refreshPreview sets the preview to the newest stored message that is no notice, so that edited
// and deleted text does not linger in the chat list.
func (s *Store) refreshPreview(ctx context.Context, chatID string) error {
	_, err := s.db.Exec(ctx, `
		UPDATE um_chat SET
			preview = COALESCE((SELECT body FROM um_message WHERE chat_id = $1 AND NOT unsent AND notice = ''
				ORDER BY timestamp_ms DESC, id DESC LIMIT 1), ''),
			last_activity_ms = MAX(last_activity_ms, COALESCE(
				(SELECT MAX(timestamp_ms) FROM um_message WHERE chat_id = $1 AND notice = ''), 0))
		WHERE id = $1
	`, chatID)
	return err
}

// DeleteMessage removes a message and returns its cached file, if it had one.
func (s *Store) DeleteMessage(ctx context.Context, id string) (paths []string, err error) {
	err = s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		paths, err = s.deleteMedia(ctx, "message_id = $1", id)
		if err != nil {
			return err
		}
		if _, err = s.db.Exec(ctx, "DELETE FROM um_reaction WHERE message_id = $1", id); err != nil {
			return err
		}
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
	if err != nil {
		return nil, err
	}
	return paths, nil
}

// AbsorbUnknownSend removes the text send of the owner that is still "unknown"
// and says the same as the message exceptID, which the network has just
// delivered: the send did arrive, and this is it. The nearest in time within
// windowMS goes, one per call, and the removed ID is returned ("" if none).
// Sends with a file are left alone.
func (s *Store) AbsorbUnknownSend(ctx context.Context, chatID, body string, timestampMS int64, exceptID string, windowMS int64) (string, error) {
	rows, err := s.db.Query(ctx, `
		SELECT id FROM um_message
		WHERE chat_id = $1 AND from_me AND status = 'unknown' AND body = $2 AND id <> $3
			AND timestamp_ms BETWEEN $4 AND $5
			AND NOT EXISTS (SELECT 1 FROM um_media WHERE message_id = um_message.id)
		ORDER BY ABS(timestamp_ms - $6), id LIMIT 1
	`, chatID, body, exceptID, timestampMS-windowMS, timestampMS+windowMS, timestampMS)
	ids, err := dbutil.NewRowIterWithError(rows, dbutil.ScanSingleColumn[string], err).AsList()
	if err != nil || len(ids) == 0 {
		return "", err
	}
	_, err = s.DeleteMessage(ctx, ids[0])
	return ids[0], err
}

// EditMessage replaces the text of a stored message. Unknown IDs and unsent messages are ignored.
func (s *Store) EditMessage(ctx context.Context, id, body string) error {
	return s.editMessage(ctx, id, body, false)
}

// EditMessageMarked replaces the text and shows the message as edited, in one write: either both happen or neither.
func (s *Store) EditMessageMarked(ctx context.Context, id, body string) error {
	return s.editMessage(ctx, id, body, true)
}

func (s *Store) editMessage(ctx context.Context, id, body string, mark bool) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		rows, err := s.db.Query(ctx, "UPDATE um_message SET body = $2, folded = $3, edited = edited OR $4 WHERE id = $1 AND NOT unsent RETURNING chat_id", id, body, Fold(body), mark)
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

const messageQuery = `
	SELECT id, chat_id, sender_id, sender_name, body, status, timestamp_ms, from_me,
		message_id IS NOT NULL, COALESCE(kind, ''), COALESCE(name, ''), COALESCE(mime, ''),
		COALESCE(size, 0), ref, COALESCE(path, ''),
		COALESCE(width, 0), COALESCE(height, 0), COALESCE(duration_ms, 0),
		edited, unsent, reply_to, reply_gone, notice,
		call_msg IS NOT NULL, COALESCE(call_video, false), COALESCE(call_missed, false), COALESCE(call_incoming, false),
		COALESCE(call_declined, false), COALESCE(call_duration_ms, 0)
	FROM um_message LEFT JOIN um_media ON message_id = id LEFT JOIN um_call ON call_msg = id
`

func scanMessage(row dbutil.Scannable) (m Message, err error) {
	var media Media
	var call Call
	var hasMedia, hasCall bool
	err = row.Scan(&m.ID, &m.ChatID, &m.SenderID, &m.SenderName, &m.Body, &m.Status, &m.TimestampMS, &m.FromMe,
		&hasMedia, &media.Kind, &media.Name, &media.MIME, &media.Size, &media.Ref, &media.Path,
		&media.Width, &media.Height, &media.DurationMS,
		&m.Edited, &m.Unsent, &m.ReplyToID, &m.ReplyGone, &m.Notice,
		&hasCall, &call.Video, &call.Missed, &call.Incoming, &call.Declined, &call.DurationMS)
	if hasMedia {
		m.Media = &media
	}
	if hasCall {
		m.Call = &call
	}
	return
}

// Message returns one message.
func (s *Store) Message(ctx context.Context, messageID string) (m Message, found bool, err error) {
	m, err = scanMessage(s.db.QueryRow(ctx, messageQuery+" WHERE id = $1", messageID))
	if errors.Is(err, sql.ErrNoRows) {
		return Message{}, false, nil
	}
	return m, err == nil, err
}

// ReplaceFailed turns a failed message into a pending one with a new ID and time,
// which keeps the file. claimed is false if there is no failed message with that
// ID, so of several callers only one gets it.
func (s *Store) ReplaceFailed(ctx context.Context, oldID, newID string, timestampMS int64) (claimed bool, err error) {
	err = s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		// The timer points at the ID, which cannot change under it: it is taken off and put on the new one.
		rows, err := s.db.Query(ctx, `
			DELETE FROM um_timed WHERE message_id = (SELECT id FROM um_message WHERE id = $1 AND status = 'failed')
			RETURNING expires_ms
		`, oldID)
		timers, err := dbutil.NewRowIterWithError(rows, dbutil.ScanSingleColumn[int64], err).AsList()
		if err != nil {
			return err
		}
		rows, err = s.db.Query(ctx, `
			UPDATE um_message SET id = $2, status = 'pending', timestamp_ms = $3
			WHERE id = $1 AND status = 'failed' RETURNING chat_id
		`, oldID, newID, timestampMS)
		chatIDs, err := dbutil.NewRowIterWithError(rows, dbutil.ScanSingleColumn[string], err).AsList()
		if err != nil || len(chatIDs) == 0 {
			return err
		}
		claimed = true
		for _, expiresMS := range timers {
			if err = s.SetTimed(ctx, newID, expiresMS); err != nil {
				return err
			}
		}
		_, err = s.db.Exec(ctx, "UPDATE um_media SET message_id = $2, used_ms = $3 WHERE message_id = $1",
			oldID, newID, timestampMS)
		if err != nil {
			return err
		}
		return s.refreshPreview(ctx, chatIDs[0])
	})
	return claimed && err == nil, err
}

// HasNotice reports whether the chat has this line of this kind, later than
// afterMS and no later than untilMS.
func (s *Store) HasNotice(ctx context.Context, chatID, notice, body string, afterMS, untilMS int64) (has bool, err error) {
	err = s.db.QueryRow(ctx, `SELECT EXISTS (SELECT 1 FROM um_message
		WHERE chat_id = $1 AND notice = $2 AND body = $3 AND timestamp_ms > $4 AND timestamp_ms <= $5)`,
		chatID, notice, body, afterMS, untilMS).Scan(&has)
	return
}

// Messages returns up to limit messages before the one with timestamp beforeMS
// and ID beforeID, oldest first. Messages are ordered by time, then ID, so one
// the network stamped like its neighbour is still reached. An empty beforeID
// means everything strictly older than beforeMS.
func (s *Store) Messages(ctx context.Context, chatID string, beforeMS int64, beforeID string, limit int) ([]Message, error) {
	rows, err := s.db.Query(ctx, messageQuery+`
		WHERE chat_id = $1 AND (timestamp_ms < $2 OR (timestamp_ms = $2 AND id < $3))
		ORDER BY timestamp_ms DESC, id DESC LIMIT $4
	`, chatID, beforeMS, beforeID, limit)
	messages, err := dbutil.NewRowIterWithError(rows, scanMessage, err).AsList()
	slices.Reverse(messages)
	return messages, err
}

// SetStatus sets "", "pending", "sent", "failed" or "unknown".
func (s *Store) SetStatus(ctx context.Context, messageID, status string) error {
	_, err := s.db.Exec(ctx, "UPDATE um_message SET status = $2 WHERE id = $1", messageID, status)
	return err
}

// SettlePending marks every pending message "unknown", for when nothing will
// answer for it any more. It returns them, with only ID and ChatID set.
func (s *Store) SettlePending(ctx context.Context) ([]Message, error) {
	rows, err := s.db.Query(ctx, "UPDATE um_message SET status = 'unknown' WHERE status = 'pending' RETURNING id, chat_id")
	return dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (m Message, err error) {
		err = row.Scan(&m.ID, &m.ChatID)
		return m, err
	}, err).AsList()
}

// Media returns a message's file. found is false if the message has none.
func (s *Store) Media(ctx context.Context, messageID string) (m Media, found bool, err error) {
	err = s.db.QueryRow(ctx, `
		SELECT kind, name, mime, size, ref, path, width, height, duration_ms FROM um_media WHERE message_id = $1
	`, messageID).Scan(&m.Kind, &m.Name, &m.MIME, &m.Size, &m.Ref, &m.Path, &m.Width, &m.Height, &m.DurationMS)
	if errors.Is(err, sql.ErrNoRows) {
		return Media{}, false, nil
	}
	return m, err == nil, err
}

// MediaPaths returns every cached file a message has.
func (s *Store) MediaPaths(ctx context.Context) ([]string, error) {
	rows, err := s.db.Query(ctx, "SELECT path FROM um_media WHERE path <> ''")
	return dbutil.NewRowIterWithError(rows, dbutil.ScanSingleColumn[string], err).AsList()
}

// PlainPaths returns the files of messages and pictures that are not sealed yet,
// each once.
func (s *Store) PlainPaths(ctx context.Context) ([]string, error) {
	rows, err := s.db.Query(ctx, `
		SELECT path FROM um_media WHERE path <> '' AND path NOT LIKE $1
		UNION SELECT path FROM um_picture WHERE path <> '' AND path NOT LIKE $1
	`, "%"+sealed.Suffix)
	return dbutil.NewRowIterWithError(rows, dbutil.ScanSingleColumn[string], err).AsList()
}

// MoveFile records that a file is now at another path, for all it belongs to.
func (s *Store) MoveFile(ctx context.Context, from, to string) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		if _, err := s.db.Exec(ctx, "UPDATE um_media SET path = $2 WHERE path = $1", from, to); err != nil {
			return err
		}
		_, err := s.db.Exec(ctx, "UPDATE um_picture SET path = $2 WHERE path = $1", from, to)
		return err
	})
}

// RemoveFiles removes cached files that the store has forgotten. A file that is
// already gone is fine. The error names no file.
func RemoveFiles(paths []string) (err error) {
	for _, path := range paths {
		removeErr := os.Remove(path)
		if removeErr == nil || errors.Is(removeErr, fs.ErrNotExist) {
			continue
		}
		var pathErr *fs.PathError
		if errors.As(removeErr, &pathErr) {
			removeErr = pathErr.Err
		}
		err = errors.Join(err, fmt.Errorf("remove cached file: %w", removeErr))
	}
	return err
}

// SetMediaPath records where a message's file is cached, the size of its content and
// when it was last used. An empty path forgets the file, and a size of 0 keeps
// the stored one. found is false if the message has no file to record.
func (s *Store) SetMediaPath(ctx context.Context, messageID, path string, size, usedMS int64) (found bool, err error) {
	return s.changedOne(ctx, `
		UPDATE um_media SET path = $2, size = CASE WHEN $3 > 0 THEN $3 ELSE size END, used_ms = $4
		WHERE message_id = $1
	`, messageID, path, size, usedMS)
}

// TouchMedia records that the files of these messages were just used, so that
// EvictMedia keeps them longer. Messages with no cached file are left alone.
func (s *Store) TouchMedia(ctx context.Context, messageIDs []string, usedMS int64) error {
	if len(messageIDs) == 0 {
		return nil
	}
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		for _, id := range messageIDs {
			_, err := s.db.Exec(ctx, "UPDATE um_media SET used_ms = $2 WHERE message_id = $1 AND path <> '' AND used_ms < $2", id, usedMS)
			if err != nil {
				return err
			}
		}
		return nil
	})
}

// EvictMedia forgets the least recently used cached files until the rest are at
// most limit bytes, and returns the paths for the caller to remove. A pending or
// failed send keeps its file, because sending it again reads from there. So does
// a file with no network reference (one we sent, or a restore brought back):
// the cache holds its only copy.
func (s *Store) EvictMedia(ctx context.Context, limit int64) (paths []string, err error) {
	type cachedFile struct {
		picture  bool
		id, path string
		status   string
		size     int64
		refetch  bool // the network can serve it again
	}
	err = s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		// Profile pictures share the cache with the files of messages.
		rows, err := s.db.Query(ctx, `
			SELECT false, message_id, path, COALESCE(status, ''), size, used_ms, ref IS NOT NULL AND length(ref) > 0
			FROM um_media LEFT JOIN um_message ON id = message_id
			WHERE path <> ''
			UNION ALL
			SELECT true, chat_id, path, '', size, used_ms, true FROM um_picture WHERE path <> ''
			ORDER BY 6, 2
		`)
		files, err := dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (f cachedFile, err error) {
			var used int64
			err = row.Scan(&f.picture, &f.id, &f.path, &f.status, &f.size, &used, &f.refetch)
			return
		}, err).AsList()
		if err != nil {
			return err
		}
		var total int64
		for _, f := range files {
			total += f.size
		}
		defer func() { s.overLimit.Store(max(total-limit, 0)) }()
		for _, f := range files {
			if total <= limit {
				break
			} else if f.status == "pending" || f.status == "failed" || !f.refetch {
				continue
			}
			if f.picture {
				_, err = s.db.Exec(ctx, "DELETE FROM um_picture WHERE chat_id = $1", f.id)
			} else {
				_, err = s.SetMediaPath(ctx, f.id, "", 0, 0)
			}
			if err != nil {
				return err
			}
			total -= f.size
			paths = append(paths, f.path)
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return paths, nil
}

// DeclineCall marks a call as turned down by the owner: it no longer rings. changed is false if the message is no call
// that still rings.
func (s *Store) DeclineCall(ctx context.Context, messageID string) (changed bool, err error) {
	res, err := s.db.Exec(ctx, "UPDATE um_call SET call_incoming = false, call_declined = true WHERE call_msg = $1 AND call_incoming", messageID)
	if err != nil {
		return false, err
	}
	n, err := res.RowsAffected()
	return n > 0, err
}
