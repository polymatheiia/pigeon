package mobile

import (
	"context"

	"unifiedmessenger/engine/store"
)

// SearchAll finds chats by name and messages by text, caption or file name in
// what this engine has stored, newest first, as JSON:
// [{"kind":"chat"|"message","chatID","chatName","isGroup","messageID","text","timestampMS","fromMe"}].
func (s *Session) SearchAll(query string) (string, error) {
	hits, err := s.engine.SearchAll(context.Background(), query)
	return toJSON(list(hits), err)
}

// Pin pins or unpins a chat of any network, and its person's other chats.
func (s *Session) Pin(network, chatID string, pinned bool) error {
	return s.engine.Pin(context.Background(), store.ChatRef{Network: network, ChatID: chatID}, pinned)
}

// Snooze puts a chat of any network off until untilMS, in unix milliseconds.
func (s *Session) Snooze(network, chatID string, untilMS int64) error {
	return s.engine.Snooze(context.Background(), store.ChatRef{Network: network, ChatID: chatID}, untilMS)
}

// Unsnooze ends a snooze, or the top place of a woken chat, with no reminder.
func (s *Session) Unsnooze(network, chatID string) error {
	return s.engine.Unsnooze(context.Background(), store.ChatRef{Network: network, ChatID: chatID})
}

// OrganiseState returns {"pinned":[{network,chatID}],"snoozed":[{network,chatID,untilMS,woken}]}.
func (s *Session) OrganiseState() (string, error) {
	state, err := s.engine.OrganiseState(context.Background())
	return toJSON(state, err)
}

// DueReminders wakes the chats whose snooze ended and returns, as JSON, one
// chat of each person whose reminder was not marked shown.
func (s *Session) DueReminders() (string, error) {
	due, err := s.engine.DueReminders(context.Background())
	return toJSON(list(due), err)
}

// Reminded records that the reminder of a chat was shown.
func (s *Session) Reminded(network, chatID string) error {
	return s.engine.Reminded(context.Background(), store.ChatRef{Network: network, ChatID: chatID})
}

// NextDueMS is when the next snooze ends or scheduled message is due, in unix
// milliseconds, or 0 if none is waiting.
func (s *Session) NextDueMS() (int64, error) {
	ms, found, err := s.engine.NextDueMS(context.Background())
	if !found {
		return 0, err
	}
	return ms, err
}

// Schedule stores a text to send to the chat at atMS and returns it as JSON.
func (s *Session) Schedule(chatID, text string, atMS int64) (string, error) {
	m, err := s.engine.Schedule(context.Background(), chatID, text, atMS, "")
	return toJSON(m, err)
}

// ScheduledMessages returns every scheduled message of this network as JSON, soonest first.
func (s *Session) ScheduledMessages() (string, error) {
	messages, err := s.engine.ScheduledMessages(context.Background())
	return toJSON(list(messages), err)
}

// EditScheduled changes the text of a message not yet sent.
func (s *Session) EditScheduled(id, text string) error {
	return s.engine.EditScheduled(context.Background(), id, text)
}

// MoveScheduled sets another time for a message not yet sent.
func (s *Session) MoveScheduled(id string, atMS int64) error {
	return s.engine.MoveScheduled(context.Background(), id, atMS)
}

// CancelScheduled deletes a scheduled message.
func (s *Session) CancelScheduled(id string) error {
	return s.engine.CancelScheduled(context.Background(), id)
}

// SendScheduledNow sends a scheduled message now and returns the sent message's ID.
func (s *Session) SendScheduledNow(id string) (string, error) {
	return s.engine.SendScheduledNow(context.Background(), id)
}

// RunDue sends what is due. The app calls it when its alarm fires and now and then.
func (s *Session) RunDue() error {
	return s.engine.RunDue(context.Background())
}

// ScheduledNotices returns, as JSON, the messages that wait for the owner and
// that the owner was not told about.
func (s *Session) ScheduledNotices() (string, error) {
	notices, err := s.engine.ScheduledNotices(context.Background())
	return toJSON(list(notices), err)
}

// ScheduledNoticed records that the owner was told about a message.
func (s *Session) ScheduledNoticed(id string) error {
	return s.engine.ScheduledNoticed(context.Background(), id)
}
