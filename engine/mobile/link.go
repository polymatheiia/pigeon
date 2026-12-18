package mobile

import (
	"context"
	"encoding/json"
	"errors"

	"unifiedmessenger/engine/core"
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

// People returns the inbox as JSON, one row per person, newest first. external
// is a JSON array of the chats of every network but Messenger: network, chatID,
// name, preview, lastActivityMS, unread, muted, request, isGroup, archived,
// lastIncomingMS and phone.
func (s *Session) People(external string) (string, error) {
	members, err := parseMembers(external)
	if err != nil {
		return "", err
	}
	rows, err := s.engine.People(context.Background(), members)
	for i := range rows {
		rows[i].Members = list(rows[i].Members)
	}
	return listJSON(rows, err)
}

func parseMembers(external string) ([]core.Member, error) {
	var members []core.Member
	if external == "" {
		return nil, nil
	}
	if err := json.Unmarshal([]byte(external), &members); err != nil {
		return nil, errors.New("expected a JSON array of chats")
	}
	return members, nil
}

// Suggestions returns, as JSON, the pairs of chats that may be one person, by
// phone number ("phone") or name ("name"). external is as for People. Nothing
// is linked by it.
func (s *Session) Suggestions(external string) (string, error) {
	members, err := parseMembers(external)
	if err != nil {
		return "", err
	}
	got, err := s.engine.Suggestions(context.Background(), members)
	return listJSON(got, err)
}

// DismissSuggestion turns a suggestion down for good.
func (s *Session) DismissSuggestion(networkA, chatA, networkB, chatB string) error {
	return s.engine.DismissSuggestion(context.Background(),
		store.ChatRef{Network: networkA, ChatID: chatA}, store.ChatRef{Network: networkB, ChatID: chatB})
}

// ReplyTargets returns as JSON where a reply to the person may go: "default"
// (the chat they wrote on last, empty if none) and "choices". external is as for People.
func (s *Session) ReplyTargets(personID int64, external string) (string, error) {
	members, err := parseMembers(external)
	if err != nil {
		return "", err
	}
	targets, err := s.engine.ReplyTargets(context.Background(), personID, members)
	targets.Choices = list(targets.Choices)
	return toJSON(targets, err)
}

// CheckReplyTarget fails unless the chat is one of the person's. The app calls it
// before it sends on a network of its own.
func (s *Session) CheckReplyTarget(personID int64, network, chatID string) error {
	return s.engine.CheckReplyTarget(context.Background(), personID, store.ChatRef{Network: network, ChatID: chatID})
}

// SendToPerson sends a text to one of the person's Messenger chats, and
// returns the stored message's ID. It refuses a chat that is not theirs.
func (s *Session) SendToPerson(personID int64, network, chatID, text string) (string, error) {
	return s.engine.SendToPerson(context.Background(), personID, store.ChatRef{Network: network, ChatID: chatID}, text)
}

// ProfilePicture returns the path of the picture of the person in a one-to-one
// chat, or "" when there is none. Only this call asks the network, and once for
// each picture: the app calls it for a picture that is on screen.
func (s *Session) ProfilePicture(chatID string) (string, error) {
	return s.engine.ProfilePicture(context.Background(), chatID)
}

// SetPersonName sets the name a person shows under; empty goes back to their newest chat's.
func (s *Session) SetPersonName(personID int64, name string) error {
	return s.engine.SetPersonName(context.Background(), personID, name)
}

// SetPersonPicture sets whose chat's picture the person shows. Empty strings
// go back to the newest chat's; a chat that is not theirs is refused.
func (s *Session) SetPersonPicture(personID int64, network, chatID string) error {
	return s.engine.SetPersonPicture(context.Background(), personID, store.ChatRef{Network: network, ChatID: chatID})
}

// NetworkChanged tells the engine what a network's chats are now: a JSON array of
// chats as for People, "" for none. It replaces what was told of that network and
// gives each one-to-one chat it did not know a person. Messenger's are not told.
func (s *Session) NetworkChanged(network, chats string) error {
	members, err := parseMembers(chats)
	if err != nil {
		return err
	}
	return s.engine.Registry().NetworkChanged(context.Background(), network, members)
}

// PeopleKnown is People from the chats the networks last told of.
func (s *Session) PeopleKnown() (string, error) {
	rows, err := s.engine.Registry().Rows(context.Background())
	for i := range rows {
		rows[i].Members = list(rows[i].Members)
	}
	return listJSON(rows, err)
}

// SuggestionsKnown is Suggestions from the chats the networks last told of.
func (s *Session) SuggestionsKnown() (string, error) {
	got, err := s.engine.Registry().Suggestions(context.Background())
	return listJSON(got, err)
}

// ReplyTargetsKnown is ReplyTargets from the chats the networks last told of.
func (s *Session) ReplyTargetsKnown(personID int64) (string, error) {
	targets, err := s.engine.Registry().ReplyTargets(context.Background(), personID)
	targets.Choices = list(targets.Choices)
	return toJSON(targets, err)
}
