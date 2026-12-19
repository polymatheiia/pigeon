package store

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"strings"
	"unicode/utf8"

	"go.mau.fi/util/dbutil"
)

// Reaction is one person's reaction to a message. EventID is the ID of the
// reaction itself, which removing it names.
type Reaction struct {
	EventID     string
	MessageID   string
	ChatID      string // filled in from the message
	SenderID    string
	SenderName  string
	Emoji       string
	FromMe      bool
	TimestampMS int64
}

// MessageReaction is the reactions of one emoji to a message.
type MessageReaction struct {
	Emoji string   `json:"emoji"`
	Count int      `json:"count"`
	Mine  bool     `json:"mine"`
	Names []string `json:"names"`
}

// Quote is what a reply points at. The text is the original's current text, not
// a copy.
type Quote struct {
	MessageID  string `json:"messageID"`
	SenderName string `json:"senderName,omitempty"`
	Body       string `json:"body,omitempty"`
	// Unsent: the original was taken back. Missing: it is not stored.
	Unsent  bool `json:"unsent,omitempty"`
	Missing bool `json:"missing,omitempty"`
}

// Allowed is what can be done with a message now. The network decides: the
// screen offers only these.
type Allowed struct {
	React  bool `json:"react"`
	Reply  bool `json:"reply"`
	Edit   bool `json:"edit"`
	Unsend bool `json:"unsend"`
	// Emoji are the only reactions the chat takes. Empty: any.
	Emoji []string `json:"emoji,omitempty"`
}

// quoteLength is the most characters of the original a quote shows.
const quoteLength = 200

// SetReaction stores a reaction and reports whether it is new. A reaction to a
// message that is not stored, or that was unsent, is not kept.
func (s *Store) SetReaction(ctx context.Context, r Reaction) (added bool, err error) {
	err = s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		err := s.db.QueryRow(ctx, "SELECT chat_id FROM um_message WHERE id = $1 AND NOT unsent", r.MessageID).Scan(&r.ChatID)
		if errors.Is(err, sql.ErrNoRows) {
			return nil
		} else if err != nil {
			return err
		}
		var existed bool
		err = s.db.QueryRow(ctx, "SELECT EXISTS (SELECT 1 FROM um_reaction WHERE event_id = $1)", r.EventID).Scan(&existed)
		if err != nil {
			return err
		}
		_, err = s.db.Exec(ctx, `
			INSERT INTO um_reaction (event_id, message_id, chat_id, sender_id, sender_name, emoji, from_me, timestamp_ms)
			VALUES ($1, $2, $3, $4, $5, $6, $7, $8)
			ON CONFLICT (event_id) DO UPDATE SET emoji = excluded.emoji
		`, r.EventID, r.MessageID, r.ChatID, r.SenderID, r.SenderName, r.Emoji, r.FromMe, r.TimestampMS)
		added = !existed
		return err
	})
	return added && err == nil, err
}

// RemoveReaction removes a reaction and returns it. found is false if it is not stored.
func (s *Store) RemoveReaction(ctx context.Context, eventID string) (r Reaction, found bool, err error) {
	err = s.db.QueryRow(ctx, `
		DELETE FROM um_reaction WHERE event_id = $1
		RETURNING event_id, message_id, chat_id, sender_id, sender_name, emoji, from_me, timestamp_ms
	`, eventID).Scan(&r.EventID, &r.MessageID, &r.ChatID, &r.SenderID, &r.SenderName, &r.Emoji, &r.FromMe, &r.TimestampMS)
	if errors.Is(err, sql.ErrNoRows) {
		return Reaction{}, false, nil
	}
	return r, err == nil, err
}

// OwnReaction returns the ID of the owner's reaction with this emoji to a message.
func (s *Store) OwnReaction(ctx context.Context, messageID, emoji string) (eventID string, found bool, err error) {
	err = s.db.QueryRow(ctx, "SELECT event_id FROM um_reaction WHERE message_id = $1 AND emoji = $2 AND from_me",
		messageID, emoji).Scan(&eventID)
	if errors.Is(err, sql.ErrNoRows) {
		return "", false, nil
	}
	return eventID, err == nil, err
}

// SetReplyTo records the message that a stored message replies to.
func (s *Store) SetReplyTo(ctx context.Context, messageID, targetID string) error {
	_, err := s.db.Exec(ctx, "UPDATE um_message SET reply_to = $2, reply_gone = false WHERE id = $1", messageID, targetID)
	return err
}

// UpsertReply stores a message together with the message it answers: both or
// neither.
func (s *Store) UpsertReply(ctx context.Context, m Message, targetID string) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		if _, err := s.UpsertMessage(ctx, m); err != nil {
			return fmt.Errorf("store message: %w", err)
		}
		if err := s.SetReplyTo(ctx, m.ID, targetID); err != nil {
			return fmt.Errorf("store reply: %w", err)
		}
		return nil
	})
}

// MarkEdited makes the message show as edited.
func (s *Store) MarkEdited(ctx context.Context, messageID string) error {
	_, err := s.db.Exec(ctx, "UPDATE um_message SET edited = true WHERE id = $1 AND NOT unsent", messageID)
	return err
}

// MarkUnsent erases a message's text, file and reactions and keeps the line
// that says it was unsent. It returns the cached file to remove. found is false
// if the message is not stored.
func (s *Store) MarkUnsent(ctx context.Context, messageID string) (paths []string, found bool, err error) {
	err = s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		rows, err := s.db.Query(ctx, "UPDATE um_message SET body = '', folded = '', unsent = true, edited = false WHERE id = $1 RETURNING chat_id", messageID)
		chatIDs, err := dbutil.NewRowIterWithError(rows, dbutil.ScanSingleColumn[string], err).AsList()
		if err != nil || len(chatIDs) == 0 {
			return err
		}
		found = true
		if paths, err = s.deleteMedia(ctx, "message_id = $1", messageID); err != nil {
			return err
		}
		if _, err = s.db.Exec(ctx, "DELETE FROM um_reaction WHERE message_id = $1", messageID); err != nil {
			return err
		}
		return s.refreshPreview(ctx, chatIDs[0])
	})
	if err != nil {
		return nil, false, err
	}
	return paths, found, nil
}

// RemoveUnsent removes an unsent message without a line. Replies to it say it
// was unsent. It returns the cached file to remove.
func (s *Store) RemoveUnsent(ctx context.Context, messageID string) (paths []string, err error) {
	err = s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		if paths, err = s.DeleteMessage(ctx, messageID); err != nil {
			return err
		}
		_, err = s.db.Exec(ctx, "UPDATE um_message SET reply_gone = true WHERE reply_to = $1", messageID)
		return err
	})
	if err != nil {
		return nil, err
	}
	return paths, nil
}

// Annotate fills in the reactions, quote, edited mark and unsent mark of
// messages, and returns them. Quotes are read from the original now.
func (s *Store) Annotate(ctx context.Context, messages []Message) ([]Message, error) {
	if len(messages) == 0 {
		return messages, nil
	}
	ids := make([]any, len(messages))
	marks := make([]string, len(messages))
	index := make(map[string]int, len(messages))
	var targets []any
	var targetMarks []string
	for i, m := range messages {
		ids[i], marks[i], index[m.ID] = m.ID, "?", i
		if m.ReplyToID != "" {
			targets, targetMarks = append(targets, m.ReplyToID), append(targetMarks, "?")
		}
	}
	in := strings.Join(marks, ",")

	type original struct {
		name, body string
		unsent     bool
	}
	originals := map[string]original{}
	if len(targets) > 0 {
		rows, err := s.db.Query(ctx, "SELECT id, sender_name, body, unsent FROM um_message WHERE id IN ("+
			strings.Join(targetMarks, ",")+")", targets...)
		if err != nil {
			return nil, err
		}
		defer rows.Close()
		for rows.Next() {
			var id string
			var o original
			if err = rows.Scan(&id, &o.name, &o.body, &o.unsent); err != nil {
				return nil, err
			}
			originals[id] = o
		}
		if err = rows.Err(); err != nil {
			return nil, err
		}
	}
	for i := range messages {
		m := &messages[i]
		o, found := originals[m.ReplyToID]
		switch {
		case m.ReplyToID == "":
		case found && o.unsent:
			m.ReplyTo = &Quote{MessageID: m.ReplyToID, Unsent: true}
		case found:
			m.ReplyTo = &Quote{MessageID: m.ReplyToID, SenderName: o.name, Body: clip(o.body)}
		case m.ReplyGone:
			m.ReplyTo = &Quote{MessageID: m.ReplyToID, Unsent: true}
		default:
			m.ReplyTo = &Quote{MessageID: m.ReplyToID, Missing: true}
		}
	}

	rrows, err := s.db.Query(ctx, `
		SELECT message_id, emoji, sender_name, from_me FROM um_reaction
		WHERE message_id IN (`+in+`) ORDER BY timestamp_ms, event_id`, ids...)
	if err != nil {
		return nil, err
	}
	defer rrows.Close()
	for rrows.Next() {
		var id, emoji, name string
		var mine bool
		if err = rrows.Scan(&id, &emoji, &name, &mine); err != nil {
			return nil, err
		}
		m := &messages[index[id]]
		at := -1
		for i, r := range m.Reactions {
			if r.Emoji == emoji {
				at = i
			}
		}
		if at < 0 {
			m.Reactions = append(m.Reactions, MessageReaction{Emoji: emoji})
			at = len(m.Reactions) - 1
		}
		r := &m.Reactions[at]
		r.Count++
		r.Mine = r.Mine || mine
		if name != "" {
			r.Names = append(r.Names, name)
		}
	}
	return messages, rrows.Err()
}

func clip(text string) string {
	if utf8.RuneCountInString(text) <= quoteLength {
		return text
	}
	return string([]rune(text)[:quoteLength]) + "…"
}
