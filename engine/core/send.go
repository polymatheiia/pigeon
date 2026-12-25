package core

import (
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"os"
	"slices"
	"sync"
	"time"
	"unicode/utf8"

	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"

	"pigeon/engine/localmatrix"
	"pigeon/engine/store"
)

// sendsPerMinute is the most messages the engine sends in a minute, across all
// chats. A person does not type this fast: it stops a loop in the app from
// becoming a flood the network takes for a bot.
const sendsPerMinute = 30

// actionsPerMinute is the same for what is not a new message: reactions,
// takings back, edits and unsends, across all chats.
const actionsPerMinute = 60

// The codes the app reads in an error's text across the gomobile boundary, which drops everything but the text. A code
// leads the text it belongs to; the app parses it in one place (EngineFault).
const (
	CodeSendRate    = "um:send-rate"
	CodePictureRate = "um:picture-rate"
)

// ErrSendRate means too many messages were sent in the last minute.
var ErrSendRate = errors.New(CodeSendRate + ": sending too fast: wait a moment")

// takeSend counts a send, or refuses it when the last minute was full. give
// takes the count back for a send that turned out not to happen, such as an
// unreadable file: only what leaves counts.
func (e *Engine) takeSend() (give func(), err error) {
	return e.takeIn(&e.sends, sendsPerMinute)
}

// takeIn counts one more in a list of the last minute's times, or refuses it
// when the list holds limit.
func (e *Engine) takeIn(list *[]time.Time, limit int) (give func(), err error) {
	e.sendsMu.Lock()
	defer e.sendsMu.Unlock()
	now := e.now()
	*list = slices.DeleteFunc(*list, func(t time.Time) bool { return now.Sub(t) >= time.Minute })
	if len(*list) >= limit {
		return nil, ErrSendRate
	}
	*list = append(*list, now)
	return sync.OnceFunc(func() {
		e.sendsMu.Lock()
		defer e.sendsMu.Unlock()
		if i := slices.Index(*list, now); i >= 0 {
			*list = slices.Delete(*list, i, i+1)
		}
	}), nil
}

// Send sends a text once. The stored message shows how it went: "sent",
// "failed" or "unknown". It is never sent again by itself.
func (e *Engine) Send(ctx context.Context, chatID, text string) (string, error) {
	portal, err := e.sendable(ctx, chatID)
	if err != nil {
		return "", err
	}
	if err = e.checkLength(ctx, portal, text); err != nil {
		return "", err
	}
	give, err := e.takeSend()
	if err != nil {
		return "", err
	}
	m := outgoing(newMessageID(), chatID, text)
	if err = e.send(ctx, portal, m); err != nil {
		give()
		return "", err
	}
	return m.ID, nil
}

// ErrTooLong means the text is longer than the chat takes. The library does not
// check, and a network may count a refusal against the account.
var ErrTooLong = errors.New("the message is too long for this chat")

// checkLength refuses a text that the chat does not take.
func (e *Engine) checkLength(ctx context.Context, portal *bridgev2.Portal, text string) error {
	caps, err := chatCaps(ctx, portal)
	if err != nil {
		return err
	}
	if limit := caps.MaxTextLength; limit > 0 && utf8.RuneCountInString(text) > limit {
		return fmt.Errorf("%w: at most %d characters", ErrTooLong, limit)
	}
	return nil
}

// ErrNotFailed means there is no failed send to try again.
var ErrNotFailed = errors.New("only a failed message can be sent again")

// Retry sends a failed message once more, and only when asked to. The new message
// takes the failed one's place. A message that is "unknown" may have arrived, so
// it is not sent again.
func (e *Engine) Retry(ctx context.Context, messageID string) (string, error) {
	failed, found, err := e.st.Message(ctx, messageID)
	if err != nil {
		return "", fmt.Errorf("read message: %w", err)
	} else if !found || failed.Status != "failed" {
		return "", ErrNotFailed
	}
	portal, err := e.sendable(ctx, failed.ChatID)
	if err != nil {
		return "", err
	}
	if failed.Media != nil {
		if _, err = os.Stat(failed.Media.Path); err != nil {
			return "", ErrMediaGone
		}
	}
	give, err := e.takeSend()
	if err != nil {
		return "", err
	}
	m := outgoing(newMessageID(), failed.ChatID, failed.Body)
	m.Media = failed.Media
	if quoted, err := e.st.Annotate(ctx, []store.Message{failed}); err == nil && quoted[0].ReplyTo != nil {
		m.ReplyTo = &store.Quote{MessageID: quoted[0].ReplyTo.MessageID}
	}
	// Of two retries only one gets the message, and only that one sends.
	claimed, err := e.st.ReplaceFailed(ctx, messageID, m.ID, m.TimestampMS)
	if err != nil {
		give()
		return "", fmt.Errorf("replace the failed message: %w", err)
	} else if !claimed {
		give()
		return "", ErrNotFailed
	}
	e.sink(localmatrix.Event{Type: "message", ChatID: m.ChatID, MessageID: messageID})
	e.queue(ctx, portal, m)
	return m.ID, nil
}

// sendable returns a chat that a message can be sent to now.
func (e *Engine) sendable(ctx context.Context, chatID string) (*bridgev2.Portal, error) {
	portal, err := e.portal(ctx, chatID)
	if err != nil {
		return nil, err
	}
	if chat, _, err := e.st.Chat(ctx, chatID); err != nil {
		return nil, err
	} else if chat.Request {
		return nil, ErrRequest
	}
	return portal, nil
}

func newMessageID() string {
	return "$" + rand.Text()
}

// outgoing is a message of ours that is about to be sent.
func outgoing(messageID, chatID, body string) store.Message {
	return store.Message{
		ID:          messageID,
		ChatID:      chatID,
		SenderID:    string(owner),
		Body:        body,
		Status:      "pending",
		TimestampMS: time.Now().UnixMilli(),
		FromMe:      true,
	}
}

// send stores an outgoing message and queues it.
func (e *Engine) send(ctx context.Context, portal *bridgev2.Portal, m store.Message) error {
	if _, err := e.st.UpsertMessage(ctx, m); err != nil {
		return fmt.Errorf("store message: %w", err)
	}
	e.queue(ctx, portal, m)
	return nil
}

// queue hands a stored pending message to the bridge. This is the one place where
// a message leaves, once per call. After a halt or a stop it is left "failed"
// instead.
func (e *Engine) queue(ctx context.Context, portal *bridgev2.Portal, m store.Message) {
	e.sink(localmatrix.Event{Type: "message", ChatID: m.ChatID, MessageID: m.ID})
	// The chat may have been checked before a halt or a stop. A bridge that was
	// stopped since stays unusable after another has started.
	if br, err := e.bridge(); err != nil || br != portal.Bridge {
		e.notSent(ctx, m)
		return
	}
	portal.Bridge.QueueMatrixEvent(ctx, &event.Event{
		ID:        id.EventID(m.ID),
		Type:      event.EventMessage,
		Sender:    owner,
		RoomID:    id.RoomID(m.ChatID),
		Timestamp: e.eventTime(ctx, m),
		Content:   content(m),
	})
}

// eventTime is the time a sent message carries to the bridge. Before it handles
// an event the bridge tells the network that everything older was read, so in a
// chat with unread messages the time is held just before the oldest of them: a
// message sent without looking at the chat, such as a scheduled one, must not
// read what the owner has not seen.
func (e *Engine) eventTime(ctx context.Context, m store.Message) int64 {
	if chat, found, err := e.st.Chat(ctx, m.ChatID); err != nil || !found || !chat.Unread {
		return m.TimestampMS
	}
	floor, ok, err := e.st.UnseenFloorMS(ctx, m.ChatID, m.ID)
	if err != nil || !ok || floor > m.TimestampMS {
		return m.TimestampMS
	}
	return floor - 1
}

// notSent marks a message that the bridge never got, so it can be sent again.
func (e *Engine) notSent(ctx context.Context, m store.Message) {
	// Left "pending", it reads as "unknown" after a restart, which is safe too.
	if err := e.st.SetStatus(context.WithoutCancel(ctx), m.ID, "failed"); err != nil {
		e.log.Err(err).Msg("Failed to store send status")
		return
	}
	e.sink(localmatrix.Event{Type: "send_status", ChatID: m.ChatID, MessageID: m.ID, Status: "failed"})
}
