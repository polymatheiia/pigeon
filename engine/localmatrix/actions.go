package localmatrix

import (
	"context"
	"errors"
	"fmt"
	"time"

	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"

	"unifiedmessenger/engine/store"
)

// disappearedReason is what the bridge gives as the reason when it removes a
// message whose disappearing timer ran out. An unsend has none.
const disappearedReason = "Message disappeared"

// storeReaction records a reaction event. A reaction to the owner's message by
// someone else notifies, when it is live and new. The chat is neither marked
// unread nor moved: a reaction is not a message.
func (c *Connector) storeReaction(ctx context.Context, roomID id.RoomID, eventID id.EventID, sender id.UserID, parsed any, timestampMS int64, live bool) error {
	content, ok := parsed.(*event.ReactionEventContent)
	if !ok || content.RelatesTo.Type != event.RelAnnotation {
		return nil
	}
	name, err := c.profileName(ctx, sender)
	if err != nil {
		return err
	}
	if timestampMS == 0 {
		timestampMS = time.Now().UnixMilli()
	}
	target, found, err := c.st.Message(ctx, string(content.RelatesTo.EventID))
	if err != nil {
		return fmt.Errorf("read reaction target: %w", err)
	} else if !found {
		return nil
	}
	added, err := c.st.SetReaction(ctx, store.Reaction{
		EventID:     string(eventID),
		MessageID:   target.ID,
		SenderID:    string(sender),
		SenderName:  name,
		Emoji:       content.RelatesTo.Key,
		FromMe:      sender == c.me,
		TimestampMS: timestampMS,
	})
	if err != nil {
		return fmt.Errorf("store reaction: %w", err)
	}
	c.sink(Event{
		Type:      "reaction",
		ChatID:    string(roomID),
		MessageID: target.ID,
		Emoji:     content.RelatesTo.Key,
		Name:      name,
		Notify:    live && added && sender != c.me && target.FromMe,
	})
	return nil
}

// unsend handles the removal of a message, by its sender or by the network. It
// returns the cached files to remove.
func (c *Connector) unsend(ctx context.Context, messageID string) ([]string, error) {
	if c.UnsendLine {
		paths, _, err := c.st.MarkUnsent(ctx, messageID)
		return paths, err
	}
	return c.st.RemoveUnsent(ctx, messageID)
}

// Expect returns a function that waits for the network's answer to an event
// the engine is about to queue: nil when it accepted it. Call it before
// queueing, and call the returned function once.
func (c *Connector) Expect(eventID string) (wait func(ctx context.Context) error) {
	answer := make(chan error, 1)
	c.waitMu.Lock()
	if c.waiting == nil {
		c.waiting = map[string]chan error{}
	}
	c.waiting[eventID] = answer
	c.waitMu.Unlock()
	return func(ctx context.Context) error {
		defer func() {
			c.waitMu.Lock()
			delete(c.waiting, eventID)
			c.waitMu.Unlock()
		}()
		select {
		case err := <-answer:
			return err
		case <-ctx.Done():
			return ctx.Err()
		}
	}
}

// ErrNotSure means the network did not say whether it did what was asked.
var ErrNotSure = errors.New("the network did not answer; it may have done it")

// answer hands the final status of an event to whoever waits for it.
func (c *Connector) answer(eventID string, ms *bridgev2.MessageStatus) {
	c.waitMu.Lock()
	answer := c.waiting[eventID]
	c.waitMu.Unlock()
	if answer == nil {
		return
	}
	var err error
	switch {
	case ms.Status == event.MessageStatusSuccess:
	case !ms.IsCertain && ms.Status != event.MessageStatusFail:
		err = ErrNotSure
	default:
		reason := ms.Message
		if reason == "" && ms.InternalError != nil {
			reason = ms.InternalError.Error()
		}
		if reason == "" {
			reason = string(ms.ErrorReason)
		}
		err = errors.New(reason)
		if !ms.IsCertain {
			err = fmt.Errorf("%w: %w", ErrNotSure, err)
		}
	}
	select {
	case answer <- err:
	default:
	}
}

// Unsend applies the removal of a message that was taken back, and returns the
// cached files to remove.
func (c *Connector) Unsend(ctx context.Context, messageID string) ([]string, error) {
	return c.unsend(ctx, messageID)
}
