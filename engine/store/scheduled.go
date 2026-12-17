package store

import (
	"context"
	"database/sql"
	"errors"
	"fmt"

	"go.mau.fi/util/dbutil"
)

// States of a scheduled message.
const (
	StateScheduled = "scheduled" // waiting for its time
	StateSending   = "sending"   // claimed by the one that sends it
	StateLate      = "late"      // too late, or its network is stopped: the owner decides
	StateFailed    = "failed"    // the network refused it, or it could not be sent: never tried again
	StateUnknown   = "unknown"   // the process ended during the send: it may have gone, so never sent again
)

// ErrNoScheduled means there is no scheduled message with that ID, or not in the state the call needs.
var ErrNoScheduled = errors.New("no such scheduled message")

// ErrScheduledSent means the message is being sent or may have been sent, so it can no longer be changed.
var ErrScheduledSent = errors.New("this message may already have been sent")

// Scheduled is a message written now to be sent later.
type Scheduled struct {
	ID        string `json:"id"`
	Network   string `json:"network"`
	ChatID    string `json:"chatID"`
	Body      string `json:"body"`
	ReplyTo   string `json:"replyTo"`
	SendAtMS  int64  `json:"sendAtMS"`
	State     string `json:"state"`
	Detail    string `json:"detail"`
	Notified  bool   `json:"notified"`
	CreatedMS int64  `json:"createdMS"`
}

const scheduledColumns = "id, network, chat_id, body, reply_to, send_at_ms, state, detail, notified, created_ms"

func scanScheduled(row dbutil.Scannable) (m Scheduled, err error) {
	err = row.Scan(&m.ID, &m.Network, &m.ChatID, &m.Body, &m.ReplyTo, &m.SendAtMS, &m.State, &m.Detail, &m.Notified, &m.CreatedMS)
	return
}

// AddScheduled stores a message to send at SendAtMS. Its state is scheduled.
func (s *Store) AddScheduled(ctx context.Context, m Scheduled) error {
	_, err := s.db.Exec(ctx, `
		INSERT INTO um_scheduled (`+scheduledColumns+`) VALUES ($1, $2, $3, $4, $5, $6, 'scheduled', '', false, $7)
	`, m.ID, m.Network, m.ChatID, m.Body, m.ReplyTo, m.SendAtMS, m.CreatedMS)
	return err
}

// ScheduledMessages returns every scheduled message, soonest first.
func (s *Store) ScheduledMessages(ctx context.Context) ([]Scheduled, error) {
	rows, err := s.db.Query(ctx, "SELECT "+scheduledColumns+" FROM um_scheduled ORDER BY send_at_ms, id")
	list, err := dbutil.NewRowIterWithError(rows, scanScheduled, err).AsList()
	if list == nil {
		list = []Scheduled{}
	}
	return list, err
}

// ScheduledByID returns one scheduled message.
func (s *Store) ScheduledByID(ctx context.Context, id string) (m Scheduled, found bool, err error) {
	m, err = scanScheduled(s.db.QueryRow(ctx, "SELECT "+scheduledColumns+" FROM um_scheduled WHERE id = $1", id))
	if errors.Is(err, sql.ErrNoRows) {
		return Scheduled{}, false, nil
	}
	return m, err == nil, err
}

// DueScheduled returns the messages whose time has come and that nobody is sending.
func (s *Store) DueScheduled(ctx context.Context, nowMS int64) ([]Scheduled, error) {
	rows, err := s.db.Query(ctx, "SELECT "+scheduledColumns+" FROM um_scheduled WHERE state = 'scheduled' AND send_at_ms <= $1 ORDER BY send_at_ms, id", nowMS)
	return dbutil.NewRowIterWithError(rows, scanScheduled, err).AsList()
}

// NextScheduledMS is the time of the first message still waiting for its time.
func (s *Store) NextScheduledMS(ctx context.Context) (ms int64, found bool, err error) {
	var next *int64
	if err = s.db.QueryRow(ctx, "SELECT MIN(send_at_ms) FROM um_scheduled WHERE state = 'scheduled'").Scan(&next); err != nil || next == nil {
		return 0, false, err
	}
	return *next, true, nil
}

// ClaimScheduled makes the caller the only one that sends the message. It is
// true once: for a message that is waiting, late or failed, never for one that
// is being sent or may have been.
func (s *Store) ClaimScheduled(ctx context.Context, id string) (bool, error) {
	return s.changedOne(ctx, "UPDATE um_scheduled SET state = 'sending', detail = '' WHERE id = $1 AND state IN ('scheduled', 'late', 'failed')", id)
}

// FinishScheduled removes a message that was handed to the network.
func (s *Store) FinishScheduled(ctx context.Context, id string) error {
	_, err := s.db.Exec(ctx, "DELETE FROM um_scheduled WHERE id = $1", id)
	return err
}

// SetScheduledState moves a message from one state to another and says why.
// It changes nothing, and says ErrNoScheduled, if the message is not in from.
func (s *Store) SetScheduledState(ctx context.Context, id, from, to, detail string) error {
	changed, err := s.changedOne(ctx, "UPDATE um_scheduled SET state = $3, detail = $4, notified = false WHERE id = $1 AND state = $2", id, from, to, detail)
	if err == nil && !changed {
		return ErrNoScheduled
	}
	return err
}

// changeable updates a message that can still be changed: waiting, late or failed.
func (s *Store) changeable(ctx context.Context, id, set string, args ...any) error {
	changed, err := s.changedOne(ctx, "UPDATE um_scheduled SET "+set+" WHERE id = $1 AND state IN ('scheduled', 'late', 'failed')", append([]any{id}, args...)...)
	if err != nil || changed {
		return err
	}
	if _, found, err := s.ScheduledByID(ctx, id); err != nil {
		return err
	} else if found {
		return ErrScheduledSent
	}
	return ErrNoScheduled
}

// EditScheduled changes the text.
func (s *Store) EditScheduled(ctx context.Context, id, body string) error {
	return s.changeable(ctx, id, "body = $2", body)
}

// MoveScheduled sets another time and makes the message wait for it again.
func (s *Store) MoveScheduled(ctx context.Context, id string, atMS int64) error {
	return s.changeable(ctx, id, "send_at_ms = $2, state = 'scheduled', detail = '', notified = false", atMS)
}

// CancelScheduled deletes a scheduled message, whatever its state.
func (s *Store) CancelScheduled(ctx context.Context, id string) error {
	changed, err := s.changedOne(ctx, "DELETE FROM um_scheduled WHERE id = $1", id)
	if err == nil && !changed {
		return ErrNoScheduled
	}
	return err
}

// NeedingNotice returns the messages that wait for the owner and have not been told about.
func (s *Store) NeedingNotice(ctx context.Context) ([]Scheduled, error) {
	rows, err := s.db.Query(ctx, "SELECT "+scheduledColumns+" FROM um_scheduled WHERE state IN ('late', 'failed', 'unknown') AND NOT notified ORDER BY send_at_ms, id")
	return dbutil.NewRowIterWithError(rows, scanScheduled, err).AsList()
}

// MarkScheduledNotified records that the owner was told about the message.
func (s *Store) MarkScheduledNotified(ctx context.Context, id string) error {
	_, err := s.db.Exec(ctx, "UPDATE um_scheduled SET notified = true WHERE id = $1", id)
	return err
}

// settleScheduled turns the sends that were in flight when the process ended
// into ones that may or may not have gone. They are never sent again.
func (s *Store) settleScheduled(ctx context.Context) error {
	_, err := s.db.Exec(ctx, "UPDATE um_scheduled SET state = 'unknown', detail = 'it may not have gone', notified = false WHERE state = 'sending'")
	if err != nil {
		return fmt.Errorf("settle scheduled messages: %w", err)
	}
	return nil
}
