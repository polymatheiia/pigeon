package core

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"time"

	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"

	"unifiedmessenger/engine/localmatrix"
	"unifiedmessenger/engine/store"
)

var (
	// ErrUnknownMessage means there is no stored message with that ID.
	ErrUnknownMessage = errors.New("unknown message")
	// ErrNotAllowed means the network does not allow this on the message now.
	ErrNotAllowed = errors.New("the network does not allow that on this message")
	// ErrEmptyText means an edit would leave nothing.
	ErrEmptyText = errors.New("a message cannot be empty")
)

// actionWait is the longest the engine waits for the network to answer an action.
const actionWait = 90 * time.Second

// target is a stored message with the chat it is in, which can be acted on now.
type target struct {
	msg    store.Message
	portal *bridgev2.Portal
	caps   *event.RoomFeatures
	allow  store.Allowed
}

// resolve finds a message and what may be done with it. An unknown message, a
// message request, and a chat that cannot be reached are refused.
func (e *Engine) resolve(ctx context.Context, messageID string) (*target, error) {
	msg, found, err := e.st.Message(ctx, messageID)
	if err != nil {
		return nil, fmt.Errorf("read message: %w", err)
	} else if !found {
		return nil, ErrUnknownMessage
	}
	if annotated, err := e.st.Annotate(ctx, []store.Message{msg}); err != nil {
		return nil, err
	} else {
		msg = annotated[0]
	}
	portal, err := e.sendable(ctx, msg.ChatID)
	if err != nil {
		return nil, err
	}
	login, err := defaultLogin(ctx, portal.Bridge)
	if err != nil {
		return nil, err
	}
	caps := login.Client.GetCapabilities(ctx, portal)
	t := &target{msg: msg, portal: portal, caps: caps}
	t.allow, err = e.allowed(ctx, portal, caps, msg)
	return t, err
}

// allowed says what can be done with a message now.
func (e *Engine) allowed(ctx context.Context, portal *bridgev2.Portal, caps *event.RoomFeatures, m store.Message) (store.Allowed, error) {
	// A message that has not gone, or is gone, has nothing to act on.
	if m.Unsent || (m.FromMe && m.Status != "sent") {
		return store.Allowed{}, nil
	}
	a := store.Allowed{
		React: caps.Reaction.Partial(),
		Reply: caps.Reply.Partial(),
		Emoji: caps.AllowedReactions,
	}
	if !m.FromMe {
		return a, nil
	}
	age := time.Since(time.UnixMilli(m.TimestampMS))
	if caps.Delete.Partial() && (caps.DeleteMaxAge == nil || caps.DeleteMaxAge.Duration <= 0 || age <= caps.DeleteMaxAge.Duration) {
		a.Unsend = true
	}
	if m.Media == nil && caps.Edit.Partial() &&
		(caps.EditMaxAge == nil || caps.EditMaxAge.Duration <= 0 || age <= caps.EditMaxAge.Duration) {
		a.Edit = true
		if caps.EditMaxCount > 0 {
			part, err := portal.Bridge.DB.Message.GetPartByMXID(ctx, id.EventID(m.ID))
			if err != nil {
				return a, fmt.Errorf("read edit count: %w", err)
			}
			a.Edit = part != nil && part.EditCount < caps.EditMaxCount
		}
	}
	return a, nil
}

// annotate fills in the facts and the allowed actions of messages.
func (e *Engine) annotate(ctx context.Context, messages []store.Message) ([]store.Message, error) {
	messages, err := e.st.Annotate(ctx, messages)
	if err != nil {
		return nil, err
	}
	type chatCaps struct {
		portal *bridgev2.Portal
		caps   *event.RoomFeatures
		ok     bool
	}
	chats := map[string]chatCaps{}
	for i, m := range messages {
		c, seen := chats[m.ChatID]
		if !seen {
			if chat, found, err := e.st.Chat(ctx, m.ChatID); err == nil && found && !chat.Request {
				if portal, err := e.portal(ctx, m.ChatID); err == nil {
					if login, err := defaultLogin(ctx, portal.Bridge); err == nil {
						c = chatCaps{portal, login.Client.GetCapabilities(ctx, portal), true}
					}
				}
			}
			chats[m.ChatID] = c
		}
		if !c.ok {
			continue
		}
		a, err := e.allowed(ctx, c.portal, c.caps, m)
		if err != nil {
			return nil, err
		}
		messages[i].Actions = &a
	}
	return messages, nil
}

// act queues an event and waits for the network to accept or refuse it. The
// store changes only after the network accepted.
func (e *Engine) act(ctx context.Context, portal *bridgev2.Portal, evt *event.Event) error {
	br, err := e.bridge()
	if err != nil || br != portal.Bridge {
		return errors.New("not connected")
	}
	wait := e.matrix().Expect(string(evt.ID))
	portal.Bridge.QueueMatrixEvent(ctx, evt)
	ctx, cancel := context.WithTimeout(ctx, actionWait)
	defer cancel()
	if err = wait(ctx); errors.Is(err, context.DeadlineExceeded) {
		return localmatrix.ErrNotSure
	}
	return err
}

func (e *Engine) actionEvent(chatID string, eventType event.Type, content event.Content) *event.Event {
	return &event.Event{
		ID:        id.EventID(newMessageID()),
		Type:      eventType,
		Sender:    owner,
		RoomID:    id.RoomID(chatID),
		Timestamp: time.Now().UnixMilli(),
		Content:   content,
	}
}

// React reacts to a message. The network takes one reaction per person: it
// replaces the owner's earlier one.
func (e *Engine) React(ctx context.Context, messageID, emoji string) error {
	t, err := e.resolve(ctx, messageID)
	if err != nil {
		return err
	}
	if !t.allow.React || emoji == "" || (len(t.allow.Emoji) > 0 && !contains(t.allow.Emoji, emoji)) {
		return ErrNotAllowed
	}
	evt := e.actionEvent(t.msg.ChatID, event.EventReaction, event.Content{Parsed: &event.ReactionEventContent{
		RelatesTo: event.RelatesTo{Type: event.RelAnnotation, EventID: id.EventID(messageID), Key: emoji},
	}})
	if err = e.act(ctx, t.portal, evt); err != nil {
		return err
	}
	_, err = e.st.SetReaction(ctx, store.Reaction{EventID: string(evt.ID), MessageID: messageID, SenderID: string(owner),
		Emoji: emoji, FromMe: true, TimestampMS: evt.Timestamp})
	e.sink(localmatrix.Event{Type: "reaction", ChatID: t.msg.ChatID, MessageID: messageID})
	return err
}

func contains(list []string, item string) bool {
	for _, s := range list {
		if s == item {
			return true
		}
	}
	return false
}

// Unreact takes the owner's reaction with this emoji back.
func (e *Engine) Unreact(ctx context.Context, messageID, emoji string) error {
	t, err := e.resolve(ctx, messageID)
	if err != nil {
		return err
	}
	reactionID, found, err := e.st.OwnReaction(ctx, messageID, emoji)
	if err != nil {
		return err
	} else if !found {
		return ErrNotAllowed
	}
	evt := e.actionEvent(t.msg.ChatID, event.EventRedaction, event.Content{Parsed: &event.RedactionEventContent{Redacts: id.EventID(reactionID)}})
	evt.Redacts = id.EventID(reactionID)
	if err = e.act(ctx, t.portal, evt); err != nil {
		return err
	}
	if _, _, err = e.st.RemoveReaction(ctx, reactionID); err != nil {
		return err
	}
	e.sink(localmatrix.Event{Type: "reaction", ChatID: t.msg.ChatID, MessageID: messageID})
	return nil
}

// Reply sends a text as a reply to a message, in the message's chat, and
// returns the stored message's ID.
func (e *Engine) Reply(ctx context.Context, messageID, text string) (string, error) {
	t, err := e.resolve(ctx, messageID)
	if err != nil {
		return "", err
	} else if !t.allow.Reply {
		return "", ErrNotAllowed
	}
	if err = e.checkLength(ctx, t.portal, text); err != nil {
		return "", err
	}
	m := outgoing(newMessageID(), t.msg.ChatID, text)
	m.ReplyTo = &store.Quote{MessageID: messageID}
	if _, err = e.st.UpsertMessage(ctx, m); err != nil {
		return "", fmt.Errorf("store message: %w", err)
	}
	if err = e.st.SetReplyTo(ctx, m.ID, messageID); err != nil {
		return "", fmt.Errorf("store reply: %w", err)
	}
	e.queue(ctx, t.portal, m)
	return m.ID, nil
}

// Edit replaces the text of one of the owner's messages.
func (e *Engine) Edit(ctx context.Context, messageID, text string) error {
	t, err := e.resolve(ctx, messageID)
	if err != nil {
		return err
	} else if !t.allow.Edit {
		return ErrNotAllowed
	} else if strings.TrimSpace(text) == "" {
		return ErrEmptyText
	}
	if err = e.checkLength(ctx, t.portal, text); err != nil {
		return err
	}
	edit := &event.MessageEventContent{MsgType: event.MsgText, Body: text}
	edit.SetEdit(id.EventID(messageID))
	if err = e.act(ctx, t.portal, e.actionEvent(t.msg.ChatID, event.EventMessage, event.Content{Parsed: edit})); err != nil {
		return err
	}
	if err = e.st.EditMessage(ctx, messageID, text); err != nil {
		return err
	}
	if err = e.st.MarkEdited(ctx, messageID); err != nil {
		return err
	}
	e.sink(localmatrix.Event{Type: "message", ChatID: t.msg.ChatID, MessageID: messageID})
	return nil
}

// Unsend takes one of the owner's messages back.
func (e *Engine) Unsend(ctx context.Context, messageID string) error {
	t, err := e.resolve(ctx, messageID)
	if err != nil {
		return err
	} else if !t.allow.Unsend {
		return ErrNotAllowed
	}
	evt := e.actionEvent(t.msg.ChatID, event.EventRedaction, event.Content{Parsed: &event.RedactionEventContent{Redacts: id.EventID(messageID)}})
	evt.Redacts = id.EventID(messageID)
	if err = e.act(ctx, t.portal, evt); err != nil {
		return err
	}
	paths, err := e.matrix().Unsend(ctx, messageID)
	if err != nil {
		return err
	}
	if err = store.RemoveFiles(paths); err != nil {
		e.log.Err(err).Msg("Failed to remove the file of an unsent message")
	}
	e.sink(localmatrix.Event{Type: "message", ChatID: t.msg.ChatID, MessageID: messageID})
	return nil
}
