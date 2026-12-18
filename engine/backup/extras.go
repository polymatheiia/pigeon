package backup

import (
	"os"
)

type ppin struct {
	Network string `json:"network"`
	ChatID  string `json:"chatID"`
}

// psnooze is a chat put off, with whether its reminder was shown.
type psnooze struct {
	Network  string `json:"network"`
	ChatID   string `json:"chatID"`
	UntilMS  int64  `json:"untilMS"`
	Woken    bool   `json:"woken"`
	Reminded bool   `json:"reminded"`
}

// pscheduled is a message written to be sent later.
type pscheduled struct {
	ID        string `json:"id"`
	Network   string `json:"network"`
	ChatID    string `json:"chatID"`
	Body      string `json:"body"`
	ReplyTo   string `json:"replyTo,omitempty"`
	SendAtMS  int64  `json:"sendAtMS"`
	State     string `json:"state"`
	Detail    string `json:"detail,omitempty"`
	Notified  bool   `json:"notified,omitempty"`
	CreatedMS int64  `json:"createdMS"`
}

// pref names a chat.
type pref struct {
	Network string `json:"network"`
	ChatID  string `json:"chatID"`
}

type pfolderRules struct {
	Networks     []string `json:"networks,omitempty"`
	GroupsOnly   bool     `json:"groupsOnly,omitempty"`
	UnreadOnly   bool     `json:"unreadOnly,omitempty"`
	Requests     bool     `json:"requests,omitempty"`
	ExcludeMuted bool     `json:"excludeMuted,omitempty"`
}

// pfolderPerson is a person put in a folder by hand, or taken out of one whose rules would take
// them in. A person is told by their chats and not by the number the store gave them: it is another
// on another phone.
type pfolderPerson struct {
	Chats    []pref `json:"chats"`
	Excluded bool   `json:"excluded,omitempty"`
}

// pfolder is a folder. The pieces list them in the order of the tabs.
type pfolder struct {
	Name   string          `json:"name"`
	Icon   string          `json:"icon,omitempty"`
	Rules  pfolderRules    `json:"rules"`
	People []pfolderPerson `json:"people,omitempty"`
}

func removeFiles(paths []string) {
	for _, p := range paths {
		if p != "" {
			_ = os.Remove(p)
		}
	}
}
