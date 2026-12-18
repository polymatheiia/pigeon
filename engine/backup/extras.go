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

func removeFiles(paths []string) {
	for _, p := range paths {
		if p != "" {
			_ = os.Remove(p)
		}
	}
}
