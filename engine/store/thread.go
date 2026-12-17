package store

import (
	"context"
	"slices"
	"strings"

	"go.mau.fi/util/dbutil"
)

// ThreadPage is one page of a person's merged thread.
type ThreadPage struct {
	Messages []Message `json:"messages"` // oldest first
	// Behind lists the chats still loading whose oldest stored message the page
	// has reached. Going further back needs their older messages first.
	Behind []string `json:"behind"`
}

// PersonMessages returns up to limit messages before the one with timestamp
// beforeMS and ID beforeID, from every chat of the person, oldest first. The
// order and the cursor are those of Messages. loadable names chats that may
// still have older messages on their network: the page stops at the oldest
// stored message of such a chat, and Behind says which, because a message that
// loads later than the page was cut would be skipped for good.
func (s *Store) PersonMessages(ctx context.Context, personID int64, beforeMS int64, beforeID string, limit int, loadable []string) (ThreadPage, error) {
	chats, err := s.PersonChats(ctx, personID)
	if err != nil {
		return ThreadPage{}, err
	}
	var ownChats []string
	for _, c := range chats {
		ownChats = append(ownChats, c.ChatID)
	}
	loadable = slices.DeleteFunc(slices.Clone(loadable), func(id string) bool { return !slices.Contains(ownChats, id) })

	oldest := map[string]messageKey{}
	var floor *messageKey
	for _, id := range loadable {
		key, found, err := s.oldestKey(ctx, id)
		if err != nil {
			return ThreadPage{}, err
		} else if !found {
			continue
		}
		oldest[id] = key
		if floor == nil || floor.less(key) {
			floor = &key
		}
	}

	query := messageQuery + `
		WHERE chat_id IN (SELECT chat_id FROM um_person_chat WHERE person_id = $1)
			AND (timestamp_ms < $2 OR (timestamp_ms = $2 AND id < $3))`
	args := []any{personID, beforeMS, beforeID}
	if floor != nil {
		query += " AND (timestamp_ms > $5 OR (timestamp_ms = $5 AND id >= $6))"
		args = append(args, limit, floor.ms, floor.id)
	} else {
		args = append(args, limit)
	}
	rows, err := s.db.Query(ctx, query+" ORDER BY timestamp_ms DESC, id DESC LIMIT $4", args...)
	messages, err := dbutil.NewRowIterWithError(rows, scanMessage, err).AsList()
	if err != nil {
		return ThreadPage{}, err
	}
	slices.Reverse(messages)

	reached := messageKey{beforeMS, beforeID}
	if len(messages) > 0 {
		reached = messageKey{messages[0].TimestampMS, messages[0].ID}
	}
	page := ThreadPage{Messages: messages}
	for _, id := range loadable {
		if key, ok := oldest[id]; ok && !key.less(reached) {
			page.Behind = append(page.Behind, id)
		}
	}
	slices.Sort(page.Behind)
	return page, nil
}

// messageKey is where a message sits in a thread: by time, then ID.
type messageKey struct {
	ms int64
	id string
}

func (a messageKey) less(b messageKey) bool {
	return a.ms < b.ms || a.ms == b.ms && strings.Compare(a.id, b.id) < 0
}

func (s *Store) oldestKey(ctx context.Context, chatID string) (key messageKey, found bool, err error) {
	rows, err := s.db.Query(ctx, "SELECT timestamp_ms, id FROM um_message WHERE chat_id = $1 ORDER BY timestamp_ms, id LIMIT 1", chatID)
	keys, err := dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (k messageKey, err error) {
		err = row.Scan(&k.ms, &k.id)
		return
	}, err).AsList()
	if err != nil || len(keys) == 0 {
		return messageKey{}, false, err
	}
	return keys[0], true, nil
}
