package core

import (
	"cmp"
	"context"
	"slices"
	"strings"

	"unifiedmessenger/engine/store"
)

// Member is one chat of a person as the inbox, the thread and the notifications
// treat it. Messenger's come from the engine's own store. The app passes in the
// chats of the networks it keeps itself (Telegram) and of the other engines.
type Member struct {
	Network        string `json:"network"`
	ChatID         string `json:"chatID"`
	Name           string `json:"name"`
	Preview        string `json:"preview"`
	LastActivityMS int64  `json:"lastActivityMS"`
	Unread         bool   `json:"unread"`
	Muted          bool   `json:"muted"`
	Request        bool   `json:"request"`
	IsGroup        bool   `json:"isGroup"`
	// Archived is a chat the network keeps out of its main list. It stays in
	// the person's thread and out of their inbox row.
	Archived bool `json:"archived"`
	// LastIncomingMS is when the person last wrote in the chat, 0 if never.
	LastIncomingMS int64 `json:"lastIncomingMS"`
	// Phone is the chat's contact number as "+" and digits, "" if the network gives none.
	Phone string `json:"phone"`
}

// PersonRow is one line of the inbox: a person with all their chats, or a group
// or a chat nobody linked, which is a row of its own with PersonID 0.
type PersonRow struct {
	PersonID       int64  `json:"personID"`
	Name           string `json:"name"`
	Preview        string `json:"preview"`
	LastActivityMS int64  `json:"lastActivityMS"`
	Unread         bool   `json:"unread"`
	// Muted is true when every network the row shows is muted. A row with one
	// muted network still notifies for the others: see Notifies.
	Muted bool `json:"muted"`
	// Picture is the chat whose profile picture the row shows: the one the
	// owner chose, else the newest chat's.
	Picture store.ChatRef `json:"picture"`
	// Request is true while every chat the row shows is a message request.
	Request bool     `json:"request"`
	Members []Member `json:"members"` // newest first, archived ones included
}

// Notifies says whether a new message in that chat may notify: the network may
// be muted while the person's other networks are not.
func (r PersonRow) Notifies(network, chatID string) bool {
	for _, m := range r.Members {
		if m.Network == network && m.ChatID == chatID {
			return !m.Muted
		}
	}
	return false
}

// members returns every chat the inbox shows: Messenger's from the store and
// the chats of the other networks that the app passed in external.
func (e *Engine) members(ctx context.Context, external []Member) ([]Member, error) {
	chats, err := e.Chats(ctx)
	if err != nil {
		return nil, err
	}
	members := make([]Member, 0, len(chats)+len(external))
	for _, c := range chats {
		members = append(members, Member{
			Network: store.NetworkMessenger, ChatID: c.ID, Name: c.Name, Preview: c.Preview,
			LastActivityMS: c.LastActivityMS, Unread: c.Unread, Muted: c.Muted, Request: c.Request, IsGroup: c.IsGroup,
		})
	}
	for _, m := range external {
		if m.Network != store.NetworkMessenger {
			members = append(members, m)
		}
	}
	return members, nil
}

// People returns the inbox, one row per person, newest first. external are the
// chats of every network but Messenger.
func (e *Engine) People(ctx context.Context, external []Member) ([]PersonRow, error) {
	members, err := e.members(ctx, external)
	if err != nil {
		return nil, err
	}
	links, err := e.st.PersonOfAll(ctx)
	if err != nil {
		return nil, err
	}
	profiles, err := e.st.PersonProfiles(ctx)
	if err != nil {
		return nil, err
	}
	return buildRows(members, links, profiles), nil
}

func buildRows(members []Member, links map[store.ChatRef]int64, profiles map[int64]store.PersonProfile) []PersonRow {
	byPerson := map[int64][]Member{}
	var alone []Member
	for _, m := range members {
		if person, ok := links[store.ChatRef{Network: m.Network, ChatID: m.ChatID}]; ok && !m.IsGroup {
			byPerson[person] = append(byPerson[person], m)
		} else {
			alone = append(alone, m)
		}
	}
	var rows []PersonRow
	for person, own := range byPerson {
		rows = append(rows, rowOf(person, own, profiles[person]))
	}
	for _, m := range alone {
		rows = append(rows, rowOf(0, []Member{m}, store.PersonProfile{}))
	}
	rows = slices.DeleteFunc(rows, func(r PersonRow) bool { return r.Members == nil })
	slices.SortFunc(rows, func(a, b PersonRow) int {
		return cmp.Or(
			cmp.Compare(b.LastActivityMS, a.LastActivityMS),
			cmp.Compare(a.PersonID, b.PersonID),
			cmp.Compare(a.Members[0].Network+"/"+a.Members[0].ChatID, b.Members[0].Network+"/"+b.Members[0].ChatID),
		)
	})
	return rows
}

// rowOf makes the row of a person's chats. A person whose chats are all
// archived has no row: it returns one without members.
func rowOf(person int64, own []Member, profile store.PersonProfile) PersonRow {
	slices.SortFunc(own, func(a, b Member) int {
		return cmp.Or(
			cmp.Compare(b.LastActivityMS, a.LastActivityMS),
			cmp.Compare(a.Network, b.Network),
			cmp.Compare(a.ChatID, b.ChatID),
		)
	})
	var shown []Member
	for _, m := range own {
		if !m.Archived {
			shown = append(shown, m)
		}
	}
	if len(shown) == 0 {
		return PersonRow{}
	}
	row := PersonRow{
		PersonID: person, Name: shown[0].Name, Preview: shown[0].Preview, LastActivityMS: shown[0].LastActivityMS,
		Muted: true, Request: true, Members: own,
	}
	row.Picture = shown[0].ref()
	if profile.Name != "" {
		row.Name = profile.Name
	}
	for _, m := range own {
		if m.ref() == profile.Picture {
			row.Picture = profile.Picture
		}
	}
	for _, m := range shown {
		row.Unread = row.Unread || m.Unread
		row.Muted = row.Muted && m.Muted
		row.Request = row.Request && m.Request
	}
	return row
}

// SetPersonName sets the name a person shows under in the inbox and the
// thread. An empty name goes back to their newest chat's.
func (e *Engine) SetPersonName(ctx context.Context, personID int64, name string) error {
	return e.st.SetPersonName(ctx, personID, strings.TrimSpace(name))
}

// SetPersonPicture sets whose chat's picture the person shows. A chat that is
// not theirs is refused; the zero ChatRef goes back to the newest chat's.
func (e *Engine) SetPersonPicture(ctx context.Context, personID int64, chat store.ChatRef) error {
	if chat != (store.ChatRef{}) {
		if err := e.CheckReplyTarget(ctx, personID, chat); err != nil {
			return err
		}
	}
	return e.st.SetPersonPicture(ctx, personID, chat)
}
