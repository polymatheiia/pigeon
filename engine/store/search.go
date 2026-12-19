package store

import (
	"cmp"
	"context"
	"slices"
	"strconv"
	"strings"
	"unicode"

	"go.mau.fi/util/dbutil"
)

// SearchHit is a chat or a message that a search found.
type SearchHit struct {
	Kind        string `json:"kind"` // "chat" or "message"
	ChatID      string `json:"chatID"`
	ChatName    string `json:"chatName"`
	IsGroup     bool   `json:"isGroup"`
	MessageID   string `json:"messageID"`
	Text        string `json:"text"` // the message's text, or its file name when it has none; a chat's preview
	TimestampMS int64  `json:"timestampMS"`
	FromMe      bool   `json:"fromMe"`
}

// foldStored indexes what an older version stored without the index.
func (s *Store) foldStored(ctx context.Context) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		for _, column := range []struct{ table, key, text, folded string }{
			{"um_chat", "id", "name", "folded_name"},
			{"um_message", "id", "body", "folded"},
			{"um_media", "message_id", "name", "folded_name"},
		} {
			rows, err := s.db.Query(ctx, "SELECT "+column.key+", "+column.text+" FROM "+column.table+" WHERE "+column.folded+" IS NULL")
			type pair struct{ key, text string }
			todo, err := dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (p pair, err error) {
				err = row.Scan(&p.key, &p.text)
				return
			}, err).AsList()
			if err != nil {
				return err
			}
			for _, p := range todo {
				_, err = s.db.Exec(ctx, "UPDATE "+column.table+" SET "+column.folded+" = $2 WHERE "+column.key+" = $1", p.key, Fold(p.text))
				if err != nil {
					return err
				}
			}
		}
		return nil
	})
}

// wordStarts is the condition that every term begins a word of the folded text.
func wordStarts(text string, terms []string, args []any) (string, []any) {
	var conds []string
	for _, term := range terms {
		args = append(args, "% "+term+"%")
		conds = append(conds, "(' ' || "+text+") LIKE $"+strconv.Itoa(len(args)))
	}
	return strings.Join(conds, " AND "), args
}

// ftsMatch is the index query for the terms: each one a prefix of a word. It says false when a term has no
// letter or digit, which the index does not hold: that search reads the messages as before.
func ftsMatch(terms []string) (string, bool) {
	parts := make([]string, len(terms))
	for i, term := range terms {
		if !strings.ContainsFunc(term, func(r rune) bool { return unicode.IsLetter(r) || unicode.IsDigit(r) }) {
			return "", false
		}
		parts[i] = `"` + strings.ReplaceAll(term, `"`, `""`) + `"*`
	}
	return strings.Join(parts, " AND "), true
}

// Search finds chats by name and messages by text, caption or file name,
// newest first, at most limit. Every word of the query must begin a word, and
// case and accents do not matter. Message requests are not searched.
func (s *Store) Search(ctx context.Context, query string, limit int) ([]SearchHit, error) {
	terms := strings.Fields(Fold(query))
	if len(terms) == 0 || limit <= 0 {
		return []SearchHit{}, nil
	}
	chatCond, args := wordStarts("COALESCE(folded_name, '')", terms, nil)
	rows, err := s.db.Query(ctx, `
		SELECT id, name, is_group, preview, last_activity_ms FROM um_chat
		WHERE NOT request AND `+chatCond+` ORDER BY last_activity_ms DESC, id LIMIT $`+strconv.Itoa(len(args)+1),
		append(args, limit)...)
	found, err := dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (h SearchHit, err error) {
		h.Kind = "chat"
		err = row.Scan(&h.ChatID, &h.ChatName, &h.IsGroup, &h.Text, &h.TimestampMS)
		return
	}, err).AsList()
	if err != nil {
		return nil, err
	}
	var from, messageCond string
	if match, ok := ftsMatch(terms); ok {
		// The index holds the folded text and the folded file name of every message.
		args = []any{match}
		from = "um_message_fts JOIN um_message ON um_message.rowid = um_message_fts.rowid"
		messageCond = "um_message_fts MATCH $1"
	} else {
		from = "um_message"
		messageCond, args = wordStarts("COALESCE(um_message.folded, '') || ' ' || COALESCE(um_media.folded_name, '')", terms, nil)
	}
	rows, err = s.db.Query(ctx, `
		SELECT um_message.id, chat_id, um_chat.name, um_chat.is_group, body, COALESCE(um_media.name, ''), timestamp_ms, from_me
		FROM `+from+` JOIN um_chat ON um_chat.id = chat_id LEFT JOIN um_media ON message_id = um_message.id
		WHERE NOT um_chat.request AND `+messageCond+` ORDER BY timestamp_ms DESC, um_message.id DESC LIMIT $`+strconv.Itoa(len(args)+1),
		append(args, limit)...)
	messages, err := dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (h SearchHit, err error) {
		var fileName string
		h.Kind = "message"
		err = row.Scan(&h.MessageID, &h.ChatID, &h.ChatName, &h.IsGroup, &h.Text, &fileName, &h.TimestampMS, &h.FromMe)
		if h.Text == "" {
			h.Text = fileName
		}
		return
	}, err).AsList()
	if err != nil {
		return nil, err
	}
	all := append(found, messages...)
	sortHits(all)
	if len(all) > limit {
		all = all[:limit]
	}
	return all, nil
}

// sortHits puts the newest first. A chat comes before a message of the same moment.
func sortHits(hits []SearchHit) {
	slices.SortStableFunc(hits, func(a, b SearchHit) int {
		if c := cmp.Compare(b.TimestampMS, a.TimestampMS); c != 0 {
			return c
		}
		return cmp.Compare(a.Kind, b.Kind)
	})
}
