package core

import (
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"strings"
	"sync"
	"time"

	"unifiedmessenger/engine/localmatrix"
	"unifiedmessenger/engine/store"
)

// lateAfter is how late a scheduled message may still be sent by itself.
const lateAfter = time.Hour

// dueGap is how long RunDue waits between two messages it sends: a burst of
// sends in the same second is what the network takes for a bot.
const dueGap = 3 * time.Second

// scheduler is what keeps scheduled messages going out one run at a time.
type scheduler struct {
	run sync.Mutex    // held for a whole RunDue: two runs never send at once
	mu  sync.Mutex    // held while one scheduled message is claimed and sent, never across a gap
	gap time.Duration // waited between two scheduled messages sent in one run
}

// ErrEmpty means there is no text to send.
var ErrEmpty = errors.New("there is nothing to send")

func (e *Engine) network() string {
	if e.cfg.Profile != nil && e.cfg.Profile.Source != "" {
		return e.cfg.Profile.Source
	}
	return store.NetworkMessenger
}

func (e *Engine) scheduledChanged(chatID string) {
	e.sink(localmatrix.Event{Type: "scheduled", ChatID: chatID})
}

// Schedule writes a message now to be sent to the chat at atMS. The chat is the
// one the owner chose, and the message goes nowhere else.
func (e *Engine) Schedule(ctx context.Context, chatID, text string, atMS int64) (store.Scheduled, error) {
	switch {
	case strings.TrimSpace(text) == "":
		return store.Scheduled{}, ErrEmpty
	case atMS <= e.now().UnixMilli():
		return store.Scheduled{}, ErrPast
	}
	chat, found, err := e.st.Chat(ctx, chatID)
	if err != nil {
		return store.Scheduled{}, err
	} else if !found {
		return store.Scheduled{}, ErrUnknownChat
	} else if chat.Request {
		return store.Scheduled{}, ErrRequest
	}
	m := store.Scheduled{
		ID: "s" + rand.Text(), Network: e.network(), ChatID: chatID, Body: text, SendAtMS: atMS,
		State: store.StateScheduled, CreatedMS: e.now().UnixMilli(),
	}
	if err = e.st.AddScheduled(ctx, m); err != nil {
		return store.Scheduled{}, fmt.Errorf("store scheduled message: %w", err)
	}
	e.scheduledChanged(chatID)
	return m, nil
}

// ScheduledMessages returns every scheduled message, soonest first.
func (e *Engine) ScheduledMessages(ctx context.Context) ([]store.Scheduled, error) {
	return e.st.ScheduledMessages(ctx)
}

// EditScheduled changes the text of a message that has not been sent.
func (e *Engine) EditScheduled(ctx context.Context, id, text string) error {
	if strings.TrimSpace(text) == "" {
		return ErrEmpty
	}
	return e.scheduleChanged(e.st.EditScheduled(ctx, id, text))
}

// MoveScheduled sets another time for a message that has not been sent. A late
// or failed one waits for it again.
func (e *Engine) MoveScheduled(ctx context.Context, id string, atMS int64) error {
	if atMS <= e.now().UnixMilli() {
		return ErrPast
	}
	return e.scheduleChanged(e.st.MoveScheduled(ctx, id, atMS))
}

// CancelScheduled deletes a scheduled message. One that may already have been
// sent is only forgotten here: nothing is unsent.
func (e *Engine) CancelScheduled(ctx context.Context, id string) error {
	return e.scheduleChanged(e.st.CancelScheduled(ctx, id))
}

func (e *Engine) scheduleChanged(err error) error {
	if err != nil {
		return err
	}
	e.scheduledChanged("")
	return nil
}

// ScheduledNotices returns the messages that wait for the owner and that the
// owner was not told about: late, refused, or sent in a way that may not have
// arrived.
func (e *Engine) ScheduledNotices(ctx context.Context) ([]store.Scheduled, error) {
	list, err := e.st.NeedingNotice(ctx)
	if list == nil {
		list = []store.Scheduled{}
	}
	return list, err
}

// ScheduledNoticed records that the owner was told.
func (e *Engine) ScheduledNoticed(ctx context.Context, id string) error {
	return e.st.MarkScheduledNotified(ctx, id)
}

// RunDue sends what is due. A message at most an hour late goes now. A later
// one, and any on a stopped or logged-out network, waits for the owner. One
// whose network is only still connecting waits for the connection, until the
// hour is out. Each message is claimed before it is sent, so however many run
// this at once, and however often, it leaves once.
func (e *Engine) RunDue(ctx context.Context) error {
	e.due.run.Lock()
	defer e.due.run.Unlock()
	due, err := e.st.DueScheduled(ctx, e.now().UnixMilli())
	if err != nil {
		return err
	}
	var errs []error
	var lastSend time.Time
	for _, m := range due {
		if wait := e.due.gap - time.Since(lastSend); !lastSend.IsZero() && wait > 0 {
			// Not under due.mu: "Send now" does not wait for the gap.
			select {
			case <-time.After(wait):
			case <-ctx.Done():
				return errors.Join(append(errs, ctx.Err())...)
			}
		}
		if e.sendDue(ctx, m, &errs) {
			lastSend = time.Now()
		}
	}
	return errors.Join(errs...)
}

// sendDue sends or holds one due message, judging it by the time it is now. It
// reports whether a send was made.
func (e *Engine) sendDue(ctx context.Context, m store.Scheduled, errs *[]error) bool {
	e.due.mu.Lock()
	defer e.due.mu.Unlock()
	late := e.now().Sub(time.UnixMilli(m.SendAtMS)) > lateAfter
	reason, wait := e.cannotSend(ctx)
	switch {
	case reason != "":
		*errs = append(*errs, e.hold(ctx, m, reason))
	case wait && late:
		*errs = append(*errs, e.hold(ctx, m, "the network did not connect in time"))
	case wait:
	case late:
		*errs = append(*errs, e.hold(ctx, m, "it is over an hour late"))
	default:
		_, err := e.deliver(ctx, m.ID)
		if err != nil && !errors.Is(err, store.ErrNoScheduled) {
			// Held or failed: the owner is told through the notices.
			e.log.Debug().Msg("Scheduled message not sent")
		}
		return true
	}
	return false
}

// cannotSend says why nothing can be sent now: reason for a stopped or
// logged-out network, which waits for the owner, and wait for one that is still
// connecting.
func (e *Engine) cannotSend(ctx context.Context) (reason string, wait bool) {
	if _, err := e.connected(); errors.Is(err, ErrHalted) {
		return "the network is stopped", false
	} else if err != nil {
		return "", true
	}
	if in, err := e.LoggedIn(ctx); err == nil && !in {
		return "the network is logged out", false
	}
	return "", false
}

func (e *Engine) hold(ctx context.Context, m store.Scheduled, reason string) error {
	err := e.st.SetScheduledState(ctx, m.ID, store.StateScheduled, store.StateLate, reason)
	if errors.Is(err, store.ErrNoScheduled) {
		return nil
	}
	e.scheduledChanged(m.ChatID)
	return err
}

// SendScheduledNow sends a scheduled, late or failed message now and returns
// the sent message's ID. A message that may already have been sent is refused.
// If nothing could be sent because the network is stopped, it stays as it was.
func (e *Engine) SendScheduledNow(ctx context.Context, id string) (string, error) {
	e.due.mu.Lock()
	defer e.due.mu.Unlock()
	return e.deliver(ctx, id)
}

// settle moves a claimed message to state, with the reason as its detail (none
// for one that goes again by itself), and returns cause with any failure to store it.
func (e *Engine) settle(ctx context.Context, id, state string, cause error) error {
	detail := cause.Error()
	if state == store.StateScheduled {
		detail = ""
	}
	if err := e.st.SetScheduledState(ctx, id, store.StateSending, state, detail); err != nil {
		return errors.Join(cause, err)
	}
	return cause
}

// deliver claims a message and sends it. Only the claim's winner sends.
func (e *Engine) deliver(ctx context.Context, id string) (string, error) {
	m, found, err := e.st.ScheduledByID(ctx, id)
	if err != nil {
		return "", err
	} else if !found {
		return "", store.ErrNoScheduled
	}
	claimed, err := e.st.ClaimScheduled(ctx, id)
	if err != nil {
		return "", err
	} else if !claimed {
		return "", store.ErrScheduledSent
	}
	// The send is made even if the caller gives up: the claim is already spent.
	ctx = context.WithoutCancel(ctx)
	messageID, err := e.Send(ctx, m.ChatID, m.Body)
	switch {
	case err == nil:
		err = e.st.FinishScheduled(ctx, id)
	case errors.Is(err, ErrHalted) || errors.Is(err, ErrStarting):
		// Nothing left. It waits for the owner, who can send it again.
		err = e.settle(ctx, id, store.StateLate, err)
	case errors.Is(err, ErrSendRate):
		// Nothing was sent and the valve opens again: it waits for the next run.
		err = e.settle(ctx, id, store.StateScheduled, err)
	default:
		err = e.settle(ctx, id, store.StateFailed, err)
	}
	e.scheduledChanged(m.ChatID)
	return messageID, err
}
