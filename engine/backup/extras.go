package backup

import (
	"context"
	"os"

	"unifiedmessenger/engine/store"
)

type ppin struct {
	Network string `json:"network"`
	ChatID  string `json:"chatID"`
}

// psnooze is a chat put off, with whether its reminder was shown.
type psnooze struct {
	Network  string `json:"network"`
	ChatID   string `json:"chatID"`
	UntilMS  int64  `json:"untilMS"`
	Woken    bool   `json:"woken"`
	Reminded bool   `json:"reminded"`
}

// pscheduled is a message written to be sent later.
type pscheduled struct {
	ID        string `json:"id"`
	Network   string `json:"network"`
	ChatID    string `json:"chatID"`
	Body      string `json:"body"`
	ReplyTo   string `json:"replyTo,omitempty"`
	SendAtMS  int64  `json:"sendAtMS"`
	State     string `json:"state"`
	Detail    string `json:"detail,omitempty"`
	Notified  bool   `json:"notified,omitempty"`
	CreatedMS int64  `json:"createdMS"`
}

// restoreOrganising adds the pins, snoozes and scheduled messages the store does not have.
func restoreOrganising(ctx context.Context, st *store.Store, app appPiece) error {
	db := st.DB()
	for _, p := range app.Pins {
		if _, err := db.Exec(ctx, "INSERT INTO um_pin (network, chat_id) VALUES ($1, $2) ON CONFLICT DO NOTHING", p.Network, p.ChatID); err != nil {
			return err
		}
	}
	for _, n := range app.Snoozes {
		if _, err := db.Exec(ctx, `INSERT INTO um_snooze (network, chat_id, until_ms, woken, reminded) VALUES ($1, $2, $3, $4, $5)
			ON CONFLICT DO NOTHING`, n.Network, n.ChatID, n.UntilMS, n.Woken, n.Reminded); err != nil {
			return err
		}
	}
	for _, m := range app.Scheduled {
		state := m.State
		if state == store.StateSending {
			// It may have gone before the backup: never sent again, as after a stop in the middle of a send.
			state = store.StateUnknown
		}
		if _, err := db.Exec(ctx, `INSERT INTO um_scheduled (id, network, chat_id, body, reply_to, send_at_ms, state, detail, notified, created_ms)
			VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10) ON CONFLICT DO NOTHING`,
			m.ID, m.Network, m.ChatID, m.Body, m.ReplyTo, m.SendAtMS, state, m.Detail, m.Notified, m.CreatedMS); err != nil {
			return err
		}
	}
	return nil
}

// restoreMessageExtras adds the message's quote, marks and reactions, and takes back a message that
// the backup says was unsent. It returns the files to remove once the transaction is done.
func restoreMessageExtras(ctx context.Context, st *store.Store, chat string, m pmsg, existed, existedUnsent bool) (remove []string, err error) {
	db := st.DB()
	if m.Unsent && existed && !existedUnsent {
		paths, _, err := st.MarkUnsent(ctx, m.ID)
		if err != nil {
			return nil, err
		}
		remove = append(remove, paths...)
	}
	if m.Unsent {
		return remove, nil
	}
	for _, r := range m.Reactions {
		_, err = db.Exec(ctx, `INSERT INTO um_reaction (event_id, message_id, chat_id, sender_id, sender_name, emoji, from_me, timestamp_ms)
			SELECT $1, $2, $3, $4, $5, $6, $7, $8 WHERE EXISTS (SELECT 1 FROM um_message WHERE id = $2 AND NOT unsent)
			ON CONFLICT DO NOTHING`, r.EventID, m.ID, chat, r.SenderID, r.SenderName, r.Emoji, r.FromMe, r.TS)
		if err != nil {
			return nil, err
		}
	}
	return remove, nil
}

// restorePersonProfile gives the person the name and picture the owner chose, where the person has none yet.
func restorePersonProfile(ctx context.Context, st *store.Store, person int64, link plink) error {
	if link.Name != "" {
		if _, err := st.DB().Exec(ctx, "UPDATE um_person SET name = $2 WHERE id = $1 AND name = ''", person, link.Name); err != nil {
			return err
		}
	}
	if link.PicChat != "" {
		if _, err := st.DB().Exec(ctx, `UPDATE um_person SET picture_network = $2, picture_chat = $3
			WHERE id = $1 AND picture_chat = ''`, person, link.PicNetwork, link.PicChat); err != nil {
			return err
		}
	}
	return nil
}

func removeFiles(paths []string) {
	for _, p := range paths {
		if p != "" {
			_ = os.Remove(p)
		}
	}
}
