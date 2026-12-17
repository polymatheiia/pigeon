package mobile

import (
	"context"

	"unifiedmessenger/engine/store"
)

// LinkChat records that a chat of another network (Telegram) is a person here.
func (s *Session) LinkChat(network, chatID string, isGroup bool) error {
	return s.engine.LinkChat(context.Background(), network, chatID, isGroup)
}

// UnlinkChat takes it back.
func (s *Session) UnlinkChat(network, chatID string) error {
	return s.engine.UnlinkChat(context.Background(), network, chatID)
}

// PersonOf returns the person a chat belongs to, 0 for a group or a chat that
// has none.
func (s *Session) PersonOf(network, chatID string) (int64, error) {
	return s.engine.PersonOf(context.Background(), store.ChatRef{Network: network, ChatID: chatID})
}

// LinkChats makes two chats one person's. Only the owner's call does this.
func (s *Session) LinkChats(networkA, chatA, networkB, chatB string) error {
	return s.engine.LinkChats(context.Background(),
		store.ChatRef{Network: networkA, ChatID: chatA}, store.ChatRef{Network: networkB, ChatID: chatB})
}

// SplitChat gives a chat a person of its own again, keeping every message.
func (s *Session) SplitChat(network, chatID string) error {
	return s.engine.SplitChat(context.Background(), store.ChatRef{Network: network, ChatID: chatID})
}

// PersonMessages returns a page of a person's merged thread as JSON, oldest
// first: {"messages": [...], "behind": [chat IDs that must load older messages
// before the thread goes further back]}. A zero beforeMS means the newest page.
func (s *Session) PersonMessages(personID, beforeMS int64, beforeID string) (string, error) {
	page, err := s.engine.PersonMessages(context.Background(), personID, beforeMS, beforeID)
	page.Messages, page.Behind = list(page.Messages), list(page.Behind)
	return toJSON(page, err)
}

// MarkPersonRead marks every chat of the person read and tells each network.
func (s *Session) MarkPersonRead(personID int64) error {
	return s.engine.MarkPersonRead(context.Background(), personID)
}
