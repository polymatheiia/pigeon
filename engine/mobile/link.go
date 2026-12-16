package mobile

import "context"

// LinkChat records that a chat of another network (Telegram) is a person here.
func (s *Session) LinkChat(network, chatID string, isGroup bool) error {
	return s.engine.LinkChat(context.Background(), network, chatID, isGroup)
}

// UnlinkChat takes it back.
func (s *Session) UnlinkChat(network, chatID string) error {
	return s.engine.UnlinkChat(context.Background(), network, chatID)
}
