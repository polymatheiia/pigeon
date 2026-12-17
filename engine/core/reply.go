package core

import (
	"cmp"
	"context"
	"errors"
	"slices"

	"unifiedmessenger/engine/store"
)

// ErrNotTheirChat means a reply was aimed at a chat that is not one of the
// person's, so nothing is sent: a wrong network is the worst mistake here.
var ErrNotTheirChat = errors.New("that chat is not one of this person's")

// ErrNotHere means the chat is of a network the app sends on itself.
var ErrNotHere = errors.New("this engine does not send on that network")

// ReplyTargets are the chats a reply to a person may go to.
type ReplyTargets struct {
	// Default is the chat they wrote on last. It is the zero value when there is none.
	Default store.ChatRef `json:"default"`
	// Choices are all chats that take a reply, the default first.
	Choices []Member `json:"choices"`
}

// ReplyTargets lists where a reply to the person may go. external are the
// chats of every network but Messenger, as for People. A message request takes
// no reply, and an archived chat is a choice but never the default.
func (e *Engine) ReplyTargets(ctx context.Context, personID int64, external []Member) (ReplyTargets, error) {
	members, err := e.personMembers(ctx, personID, external)
	if err != nil {
		return ReplyTargets{}, err
	}
	return replyTargets(members), nil
}

func replyTargets(members []Member) ReplyTargets {
	var choices []Member
	for _, m := range members {
		if !m.Request {
			choices = append(choices, m)
		}
	}
	// Chats that are not archived first, then the one they wrote in last, then
	// the most recent chat; the network and ID make the order the same every time.
	slices.SortFunc(choices, func(a, b Member) int {
		return cmp.Or(
			cmp.Compare(boolInt(a.Archived), boolInt(b.Archived)),
			cmp.Compare(b.LastIncomingMS, a.LastIncomingMS),
			cmp.Compare(b.LastActivityMS, a.LastActivityMS),
			cmp.Compare(a.Network, b.Network),
			cmp.Compare(a.ChatID, b.ChatID),
		)
	})
	var targets ReplyTargets
	targets.Choices = choices
	if len(choices) > 0 && !choices[0].Archived {
		targets.Default = store.ChatRef{Network: choices[0].Network, ChatID: choices[0].ChatID}
	}
	return targets
}

func boolInt(b bool) int {
	if b {
		return 1
	}
	return 0
}

// personMembers returns the person's chats: Messenger's from the store, the
// others from what the app passed that the person owns.
func (e *Engine) personMembers(ctx context.Context, personID int64, external []Member) ([]Member, error) {
	own, err := e.st.PersonChats(ctx, personID)
	if err != nil {
		return nil, err
	}
	chats, err := e.Chats(ctx)
	if err != nil {
		return nil, err
	}
	var members []Member
	for _, c := range own {
		switch {
		case c.Network == store.NetworkMessenger:
			for _, chat := range chats {
				if chat.ID == c.ChatID {
					m := Member{
						Network: c.Network, ChatID: chat.ID, Name: chat.Name, Preview: chat.Preview,
						LastActivityMS: chat.LastActivityMS, Unread: chat.Unread, Muted: chat.Muted, Request: chat.Request,
					}
					if m.LastIncomingMS, err = e.st.LastIncomingMS(ctx, chat.ID); err != nil {
						return nil, err
					}
					members = append(members, m)
				}
			}
		default:
			for _, m := range external {
				if m.Network == c.Network && m.ChatID == c.ChatID {
					members = append(members, m)
				}
			}
		}
	}
	return members, nil
}

// CheckReplyTarget returns ErrNotTheirChat unless the chat is one of the
// person's. The app calls it before it sends on a network of its own.
func (e *Engine) CheckReplyTarget(ctx context.Context, personID int64, target store.ChatRef) error {
	own, err := e.st.PersonChats(ctx, personID)
	if err != nil {
		return err
	}
	if !slices.Contains(own, target) {
		return ErrNotTheirChat
	}
	return nil
}

// SendToPerson sends a text to one of the person's Messenger chats, and
// refuses any chat that is not theirs. A chat of another network is the app's
// to send on, after CheckReplyTarget.
func (e *Engine) SendToPerson(ctx context.Context, personID int64, target store.ChatRef, text string) (string, error) {
	if err := e.CheckReplyTarget(ctx, personID, target); err != nil {
		return "", err
	}
	if target.Network != store.NetworkMessenger {
		return "", ErrNotHere
	}
	return e.Send(ctx, target.ChatID, text)
}
