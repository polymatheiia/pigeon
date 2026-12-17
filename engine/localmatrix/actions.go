package localmatrix

import (
	"context"
	"fmt"
	"time"

	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"

	"unifiedmessenger/engine/store"
)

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
