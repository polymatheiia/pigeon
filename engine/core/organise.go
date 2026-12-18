package core

import (
	"context"
	"errors"
	"time"

	"unifiedmessenger/engine/localmatrix"
	"unifiedmessenger/engine/store"
)

// searchLimit is the most hits one search returns.
const searchLimit = 50

// ErrPast means a time is not in the future.
var ErrPast = errors.New("that time has already passed")

// SearchAll finds chats by name and messages by text, caption and file name in
// everything this engine has stored, newest first. It makes no request, so it
// works while the network is stopped.
func (e *Engine) SearchAll(ctx context.Context, query string) ([]store.SearchHit, error) {
	return e.st.Search(ctx, query, searchLimit)
}

func (e *Engine) organised(chat store.ChatRef) {
	e.sink(localmatrix.Event{Type: "organise", ChatID: chat.ChatID})
}

// Pin pins or unpins a chat, and its person's other chats with it. Chats of any
// network can be kept here: this store is where the app keeps what the owner
// pinned and snoozed.
func (e *Engine) Pin(ctx context.Context, chat store.ChatRef, pinned bool) error {
	if err := e.st.Pin(ctx, chat, pinned); err != nil {
		return err
	}
	e.organised(chat)
	return nil
}

// Snooze puts a chat, and its person's other chats, off until untilMS.
func (e *Engine) Snooze(ctx context.Context, chat store.ChatRef, untilMS int64) error {
	if untilMS <= e.now().UnixMilli() {
		return ErrPast
	}
	if err := e.st.Snooze(ctx, chat, untilMS); err != nil {
		return err
	}
	e.organised(chat)
	return nil
}

// Unsnooze ends a snooze, or the top place of a woken chat, with no reminder.
func (e *Engine) Unsnooze(ctx context.Context, chat store.ChatRef) error {
	if err := e.st.Unsnooze(ctx, chat); err != nil {
		return err
	}
	e.organised(chat)
	return nil
}

// OrganiseState returns what is pinned and snoozed.
func (e *Engine) OrganiseState(ctx context.Context) (store.Organise, error) {
	return e.st.Organise(ctx)
}

// DueReminders wakes the chats whose snooze has ended and returns one chat for
// each person whose reminder was not shown yet. Until Reminded says it was, a
// chat is returned again, so a reminder is not lost to a crash.
func (e *Engine) DueReminders(ctx context.Context) ([]store.ChatRef, error) {
	before, err := e.st.Organise(ctx)
	if err != nil {
		return nil, err
	}
	due, err := e.st.WakeDue(ctx, e.now().UnixMilli())
	if err != nil {
		return nil, err
	}
	if after, err := e.st.Organise(ctx); err == nil && !sameSnoozes(before, after) {
		e.sink(localmatrix.Event{Type: "organise"})
	}
	return due, nil
}

func sameSnoozes(a, b store.Organise) bool {
	if len(a.Snoozed) != len(b.Snoozed) {
		return false
	}
	for i := range a.Snoozed {
		if a.Snoozed[i] != b.Snoozed[i] {
			return false
		}
	}
	return true
}

// Reminded records that the reminder of a chat was shown.
func (e *Engine) Reminded(ctx context.Context, chat store.ChatRef) error {
	return e.st.MarkReminded(ctx, chat)
}

// dueBackoff is how long the alarm waits when something due could not be done
// yet, such as a message that waits for the network.
const dueBackoff = 30 * time.Second

// NextDueMS is when the next snooze ends or scheduled message is due, for the
// alarm that wakes the app.
func (e *Engine) NextDueMS(ctx context.Context) (ms int64, found bool, err error) {
	snooze, foundSnooze, err := e.st.NextSnoozeMS(ctx)
	if err != nil {
		return 0, false, err
	}
	scheduled, foundScheduled, err := e.st.NextScheduledMS(ctx)
	if err != nil {
		return 0, false, err
	}
	switch {
	case foundSnooze && foundScheduled:
		ms, found = min(snooze, scheduled), true
	case foundSnooze:
		ms, found = snooze, true
	default:
		ms, found = scheduled, foundScheduled
	}
	// Something due that is still here waits for the network: asking again at once would make a loop.
	if now := e.now(); found && ms <= now.UnixMilli() {
		ms = now.Add(dueBackoff).UnixMilli()
	}
	return ms, found, nil
}
