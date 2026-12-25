package core

import (
	"context"
	"fmt"
	"time"

	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"

	"pigeon/engine/localmatrix"
)

// setOwed notes whether the network still has to be told that a chat was read
// here. The store keeps it, so a restart does not lose it; the map answers when
// the store could not be written.
func (e *Engine) setOwed(chatID string, owed bool) {
	e.receiptsMu.Lock()
	defer e.receiptsMu.Unlock()
	e.setOwedLocked(chatID, owed)
}

func (e *Engine) setOwedLocked(chatID string, owed bool) {
	if err := e.st.SetReceiptOwed(context.Background(), chatID, owed); err != nil {
		e.log.Err(err).Msg("Failed to store read receipt owed")
	}
	if !owed {
		delete(e.owed, chatID)
		return
	}
	if e.owed == nil {
		e.owed = map[string]bool{}
	}
	e.owed[chatID] = true
}

func (e *Engine) isOwed(chatID string) bool {
	e.receiptsMu.Lock()
	defer e.receiptsMu.Unlock()
	if e.owed[chatID] {
		return true
	}
	owed, err := e.st.ReceiptOwed(context.Background(), chatID)
	if err != nil {
		e.log.Err(err).Msg("Failed to read read receipt owed")
	}
	return owed
}

// MarkRead marks the chat read here and tells the network that it was read up to
// its newest incoming message. The network is told once for each message, and
// only when something was unread here: opening a chat again sends nothing. If
// the network could not be reached then, the next opening tells it. On a
// message request the network is not told.
func (e *Engine) MarkRead(ctx context.Context, chatID string) error {
	changed, err := e.st.SetUnread(ctx, chatID, false)
	if err != nil {
		return fmt.Errorf("mark chat read: %w", err)
	} else if changed {
		e.sink(localmatrix.Event{Type: "read", ChatID: chatID})
		// Owed until it is queued: a refusal below must not lose it.
		e.setOwed(chatID, true)
	}
	if chat, _, err := e.st.Chat(ctx, chatID); err != nil || chat.Request {
		if err == nil {
			e.setOwed(chatID, false)
		}
		return err
	}
	portal, err := e.portal(ctx, chatID)
	if err != nil {
		return err
	} else if !e.isOwed(chatID) {
		return nil
	}
	newest, err := e.st.NewestIncomingID(ctx, chatID)
	if err != nil {
		return err
	} else if newest == "" {
		e.setOwed(chatID, false)
		// Nothing to name in a receipt. Noted, so that the network listing the chat
		// again does not make it unread again.
		return e.st.SetSeenMS(ctx, chatID, time.Now().UnixMilli())
	}
	// The bridge that took the portal may have been stopped since.
	if br, err := e.bridge(); err != nil || br != portal.Bridge {
		if err == nil {
			err = ErrStopped
		}
		return err
	}
	e.receiptsMu.Lock()
	e.setOwedLocked(chatID, false)
	if e.receipted[chatID] == newest {
		e.receiptsMu.Unlock()
		return nil
	}
	if e.receipted == nil {
		e.receipted = map[string]string{}
	}
	e.receipted[chatID] = newest
	e.receiptsMu.Unlock()
	portal.Bridge.QueueMatrixEvent(ctx, &event.Event{
		Type:   event.EphemeralEventReceipt,
		RoomID: id.RoomID(chatID),
		Content: event.Content{Parsed: &event.ReceiptEventContent{
			id.EventID(newest): {event.ReceiptTypeRead: {owner: {Timestamp: time.Now()}}},
		}},
		Mautrix: event.MautrixInfo{EventSource: event.SourceEphemeral},
	})
	return nil
}
