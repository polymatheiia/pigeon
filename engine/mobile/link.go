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

// DismissSuggestion turns a suggestion down for good.
func (s *Session) DismissSuggestion(networkA, chatA, networkB, chatB string) error {
	return s.engine.DismissSuggestion(context.Background(),
		store.ChatRef{Network: networkA, ChatID: chatA}, store.ChatRef{Network: networkB, ChatID: chatB})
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

// People returns the inbox as JSON, one row per person, newest first, from the chats the networks last told of:
// network, chatID, name, preview, lastActivityMS, unread, muted, request, isGroup, archived, lastIncomingMS and phone.
func (s *Session) People() (string, error) {
	rows, err := s.engine.Registry().Rows(context.Background())
	for i := range rows {
		rows[i].Members = list(rows[i].Members)
	}
	return listJSON(rows, err)
}

// Suggestions returns, as JSON, the pairs of chats that may be one person, by phone number ("phone") or name
// ("name"), from the chats the networks last told of. Nothing is linked by it.
func (s *Session) Suggestions() (string, error) {
	got, err := s.engine.Registry().Suggestions(context.Background())
	return listJSON(got, err)
}

// ReplyTargets returns as JSON where a reply to the person may go: "default" (the chat they wrote on last,
// empty if none) and "choices".
func (s *Session) ReplyTargets(personID int64) (string, error) {
	targets, err := s.engine.Registry().ReplyTargets(context.Background(), personID)
	targets.Choices = list(targets.Choices)
	return toJSON(targets, err)
}

// Folders returns the folders in order as JSON, each with its counts:
// [{"id","name","icon","position","rules":{"networks":[],"groupsOnly","unreadOnly","requests","excludeMuted"},
// "people","unread","mutedUnread"}]. unread leaves out snoozed people, requests and muted people, which
// mutedUnread counts.
func (s *Session) Folders() (string, error) {
	all, err := s.engine.Folders(context.Background())
	for i := range all {
		all[i].Rules.Networks = list(all[i].Rules.Networks)
	}
	return listJSON(all, err)
}

// FolderPeople returns the rows of a folder as People() does, in the same order.
func (s *Session) FolderPeople(folderID int64) (string, error) {
	rows, err := s.engine.FolderPeople(context.Background(), folderID)
	for i := range rows {
		rows[i].Members = list(rows[i].Members)
	}
	return listJSON(rows, err)
}

// CreateFolder adds a folder after the others and returns its ID. rules is a JSON object of the
// folder's rules ({"networks":["telegram"],"groupsOnly":false,"unreadOnly":false,"requests":false,
// "excludeMuted":false}), "" for none.
func (s *Session) CreateFolder(name, icon, rules string) (int64, error) {
	parsed, err := parseRules(rules)
	if err != nil {
		return 0, err
	}
	return s.engine.CreateFolder(context.Background(), name, icon, parsed)
}

// RenameFolder sets the name and the icon of a folder.
func (s *Session) RenameFolder(folderID int64, name, icon string) error {
	return s.engine.RenameFolder(context.Background(), folderID, name, icon)
}

// SetFolderRules replaces the rules of a folder; people added by hand stay.
func (s *Session) SetFolderRules(folderID int64, rules string) error {
	parsed, err := parseRules(rules)
	if err != nil {
		return err
	}
	return s.engine.SetFolderRules(context.Background(), folderID, parsed)
}

// MoveFolder moves a folder one place up or down; at an end nothing changes.
func (s *Session) MoveFolder(folderID int64, up bool) error {
	delta := 1
	if up {
		delta = -1
	}
	return s.engine.MoveFolder(context.Background(), folderID, delta)
}

// DeleteFolder removes a folder; the people stay.
func (s *Session) DeleteFolder(folderID int64) error {
	return s.engine.DeleteFolder(context.Background(), folderID)
}

// AddToFolder puts a person in a folder by hand. A group has no person: its row has ID 0 and is refused.
func (s *Session) AddToFolder(folderID, personID int64) error {
	return s.engine.AddToFolder(context.Background(), folderID, personID)
}

// RemoveFromFolder takes a person out of a folder, also one whose rules would take them in.
func (s *Session) RemoveFromFolder(folderID, personID int64) error {
	return s.engine.RemoveFromFolder(context.Background(), folderID, personID)
}

func parseRules(rules string) (store.FolderRules, error) {
	var parsed store.FolderRules
	if rules == "" {
		return parsed, nil
	}
	if err := json.Unmarshal([]byte(rules), &parsed); err != nil {
		return store.FolderRules{}, errors.New("expected a JSON object of folder rules")
	}
	return parsed, nil
}

// AddChatToFolder puts a chat in a folder by hand: its person if it has one, else the chat itself,
// which is how a group is added.
func (s *Session) AddChatToFolder(folderID int64, network, chatID string) error {
	return s.engine.AddChatToFolder(context.Background(), folderID, store.ChatRef{Network: network, ChatID: chatID})
}

// RemoveChatFromFolder takes a chat, or its person, out of a folder, also one whose rules would take it in.
func (s *Session) RemoveChatFromFolder(folderID int64, network, chatID string) error {
	return s.engine.RemoveChatFromFolder(context.Background(), folderID, store.ChatRef{Network: network, ChatID: chatID})
}
