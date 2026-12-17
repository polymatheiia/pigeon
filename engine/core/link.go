package core

import (
	"context"
	"errors"
	"fmt"
	"math"

	"unifiedmessenger/engine/store"
)

// ErrNotLinkable means a chat has no person to link: it is a group, or a chat
// of another network that was never given one.
var ErrNotLinkable = errors.New("only a one-to-one chat with a person can be linked")

// LinkChat gives a one-to-one chat of a network that keeps its messages
// elsewhere (Telegram) a person here. Groups have none.
func (e *Engine) LinkChat(ctx context.Context, network, chatID string, isGroup bool) error {
	_, err := e.st.LinkChat(ctx, network, chatID, isGroup)
	return err
}

// UnlinkChat removes the link, and the person when it was their last chat.
func (e *Engine) UnlinkChat(ctx context.Context, network, chatID string) error {
	return e.st.UnlinkChat(ctx, network, chatID)
}

// PersonOf returns the person a chat belongs to, 0 for a group or a chat that
// has none.
func (e *Engine) PersonOf(ctx context.Context, chat store.ChatRef) (int64, error) {
	id, _, err := e.st.Person(ctx, chat.Network, chat.ChatID)
	return id, err
}

// LinkChats makes two chats one person's, on the owner's word and never by
// itself. Each keeps its messages. A message request among them, or among the
// chats of either person, is accepted first: if the network refuses, nothing
// is linked.
func (e *Engine) LinkChats(ctx context.Context, a, b store.ChatRef) error {
	var people [2]int64
	var chats []store.ChatRef
	for i, c := range []store.ChatRef{a, b} {
		id, found, err := e.st.Person(ctx, c.Network, c.ChatID)
		if err != nil {
			return err
		} else if !found {
			return ErrNotLinkable
		}
		people[i] = id
		own, err := e.st.PersonChats(ctx, id)
		if err != nil {
			return err
		}
		chats = append(chats, own...)
	}
	for _, c := range chats {
		if c.Network != store.NetworkMessenger {
			continue
		}
		if err := e.AcceptRequest(ctx, c.ChatID); err != nil {
			return fmt.Errorf("accept before linking: %w", err)
		}
	}
	return e.st.MergePersons(ctx, people[0], people[1])
}

// SplitChat takes a chat out of the person it was linked to and gives it a
// person of its own again. No message is lost or moved.
func (e *Engine) SplitChat(ctx context.Context, chat store.ChatRef) error {
	_, err := e.st.SplitChat(ctx, chat.Network, chat.ChatID)
	return err
}

// PersonMessages returns a page of a person's thread, merged from all their
// chats, before the message with time beforeMS and ID beforeID (zero or less
// for the newest page), oldest first. Behind names the chats that have to load
// older messages (LoadOlder) before the thread can go further back. While the
// connection is down no chat counts as able to load.
func (e *Engine) PersonMessages(ctx context.Context, personID, beforeMS int64, beforeID string) (store.ThreadPage, error) {
	if beforeMS <= 0 {
		beforeMS = math.MaxInt64
	}
	chats, err := e.st.PersonChats(ctx, personID)
	if err != nil {
		return store.ThreadPage{}, err
	}
	var loadable []string
	for _, c := range chats {
		if c.Network == store.NetworkMessenger && e.canLoadOlder(ctx, c.ChatID) {
			loadable = append(loadable, c.ChatID)
		}
	}
	page, err := e.st.PersonMessages(ctx, personID, beforeMS, beforeID, pageSize, loadable)
	if err != nil {
		return store.ThreadPage{}, err
	}
	page.Messages, err = e.annotate(ctx, page.Messages)
	return page, err
}

// canLoadOlder says whether the network may still have older messages of a chat.
func (e *Engine) canLoadOlder(ctx context.Context, chatID string) bool {
	portal, err := e.portal(ctx, chatID)
	if err != nil {
		return false
	}
	task, err := portal.Bridge.DB.BackfillTask.GetNextForPortal(ctx, portal.PortalKey, true)
	return err == nil && (task == nil || !task.IsDone)
}

// MarkPersonRead marks every chat of a person that the thread shows as read,
// and tells each network. A chat that fails does not stop the others.
func (e *Engine) MarkPersonRead(ctx context.Context, personID int64) error {
	chats, err := e.st.PersonChats(ctx, personID)
	if err != nil {
		return err
	}
	var errs []error
	for _, c := range chats {
		if c.Network == store.NetworkMessenger {
			errs = append(errs, e.MarkRead(ctx, c.ChatID))
		}
	}
	return errors.Join(errs...)
}
