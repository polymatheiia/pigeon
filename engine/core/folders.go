package core

import (
	"context"
	"slices"

	"unifiedmessenger/engine/localmatrix"
	"unifiedmessenger/engine/store"
)

// FolderInfo is a folder with what the tab shows. Unread counts the people with
// something unread whose chats are not all muted, MutedUnread those whose are;
// a person who is snoozed, a message request, or archived does not count, as in
// the main list. People counts everyone the folder lists.
type FolderInfo struct {
	ID          int64             `json:"id"`
	Name        string            `json:"name"`
	Icon        string            `json:"icon"`
	Position    int               `json:"position"`
	Rules       store.FolderRules `json:"rules"`
	People      int               `json:"people"`
	Unread      int               `json:"unread"`
	MutedUnread int               `json:"mutedUnread"`
}

// folderView is everything a folder's rows are worked out from, read once.
type folderView struct {
	rows    []PersonRow
	folders []store.Folder
	by      map[int64]map[int64]bool         // folder -> person -> excluded
	byChat  map[int64]map[store.ChatRef]bool // folder -> chat with no person -> excluded
	snoozed func(PersonRow) bool
}

func (r *Registry) folderView(ctx context.Context) (folderView, error) {
	rows, err := r.Rows(ctx)
	if err != nil {
		return folderView{}, err
	}
	folders, err := r.st.Folders(ctx)
	if err != nil {
		return folderView{}, err
	}
	hand, err := r.st.FolderMembers(ctx)
	if err != nil {
		return folderView{}, err
	}
	chatHand, err := r.st.FolderChatMembers(ctx)
	if err != nil {
		return folderView{}, err
	}
	organised, err := r.st.OrganiseByPerson(ctx)
	if err != nil {
		return folderView{}, err
	}
	w := folderView{rows: rows, folders: folders, by: map[int64]map[int64]bool{}, byChat: map[int64]map[store.ChatRef]bool{}}
	for _, m := range chatHand {
		if w.byChat[m.FolderID] == nil {
			w.byChat[m.FolderID] = map[store.ChatRef]bool{}
		}
		w.byChat[m.FolderID][m.Chat] = m.Excluded
	}
	for _, m := range hand {
		if w.by[m.FolderID] == nil {
			w.by[m.FolderID] = map[int64]bool{}
		}
		w.by[m.FolderID][m.PersonID] = m.Excluded
	}
	people := map[int64]bool{} // a person's snooze that has not ended
	for _, n := range organised.SnoozedPeople {
		people[n.PersonID] = !n.Woken
	}
	chats := map[store.ChatRef]bool{}
	for _, n := range organised.Snoozed {
		chats[store.ChatRef{Network: n.Network, ChatID: n.ChatID}] = !n.Woken
	}
	w.snoozed = func(row PersonRow) bool {
		if row.PersonID != 0 {
			return people[row.PersonID]
		}
		return chats[row.Members[0].ref()]
	}
	return w, nil
}

// matches says whether the rules take the row in by themselves: every rule that
// is set must hold.
func matches(rules store.FolderRules, row PersonRow) bool {
	if !rules.Admits() {
		return false
	}
	if len(rules.Networks) > 0 {
		on := false
		for _, m := range row.Members {
			on = on || !m.Archived && slices.Contains(rules.Networks, m.Network)
		}
		if !on {
			return false
		}
	}
	if rules.GroupsOnly && !(row.PersonID == 0 && row.Members[0].IsGroup) {
		return false
	}
	if rules.UnreadOnly && !row.Unread {
		return false
	}
	return !rules.Requests || row.Request
}

// in lists the rows of a folder, in the order of the inbox. A message request is
// in only a folder that asks for requests; ExcludeMuted leaves muted rows out.
func (w folderView) in(f store.Folder) []PersonRow {
	var out []PersonRow
	for _, row := range w.rows {
		excluded, byHand := w.by[f.ID][row.PersonID]
		if row.PersonID == 0 {
			// A group, or a chat nobody linked, is in by its chat.
			excluded, byHand = w.byChat[f.ID][row.Members[0].ref()]
		}
		switch {
		case byHand && excluded:
			continue
		case !byHand && !matches(f.Rules, row):
			continue
		}
		if row.Request && !f.Rules.Requests || row.Muted && f.Rules.ExcludeMuted {
			continue
		}
		out = append(out, row)
	}
	return out
}

// Folders lists the folders in order, each with its counts.
func (r *Registry) Folders(ctx context.Context) ([]FolderInfo, error) {
	w, err := r.folderView(ctx)
	if err != nil {
		return nil, err
	}
	out := make([]FolderInfo, 0, len(w.folders))
	for _, f := range w.folders {
		info := FolderInfo{ID: f.ID, Name: f.Name, Icon: f.Icon, Position: f.Position, Rules: f.Rules}
		for _, row := range w.in(f) {
			info.People++
			if !row.Unread || row.Request || w.snoozed(row) {
				continue
			}
			if row.Muted {
				info.MutedUnread++
			} else {
				info.Unread++
			}
		}
		out = append(out, info)
	}
	return out, nil
}

// FolderPeople lists the rows of a folder, in the order of the inbox: pinned
// and woken first. A person is in a folder if they were added by hand, or the
// folder's rules take them in and they were not taken out.
func (r *Registry) FolderPeople(ctx context.Context, folderID int64) ([]PersonRow, error) {
	w, err := r.folderView(ctx)
	if err != nil {
		return nil, err
	}
	for _, f := range w.folders {
		if f.ID == folderID {
			return w.in(f), nil
		}
	}
	return nil, store.ErrNoFolder
}

func (e *Engine) foldersChanged() {
	e.sink(localmatrix.Event{Type: "organise"})
}

// Folders lists the folders in order with their counts.
func (e *Engine) Folders(ctx context.Context) ([]FolderInfo, error) { return e.reg.Folders(ctx) }

// FolderPeople lists the rows of a folder.
func (e *Engine) FolderPeople(ctx context.Context, folderID int64) ([]PersonRow, error) {
	return e.reg.FolderPeople(ctx, folderID)
}

// CreateFolder adds a folder after the others and returns its ID.
func (e *Engine) CreateFolder(ctx context.Context, name, icon string, rules store.FolderRules) (int64, error) {
	id, err := e.st.CreateFolder(ctx, name, icon, rules)
	if err == nil {
		e.foldersChanged()
	}
	return id, err
}

// RenameFolder sets the name and icon of a folder.
func (e *Engine) RenameFolder(ctx context.Context, id int64, name, icon string) error {
	return e.changedFolders(e.st.RenameFolder(ctx, id, name, icon))
}

// SetFolderRules replaces a folder's rules.
func (e *Engine) SetFolderRules(ctx context.Context, id int64, rules store.FolderRules) error {
	return e.changedFolders(e.st.SetFolderRules(ctx, id, rules))
}

// MoveFolder moves a folder one place up (delta below 0) or down.
func (e *Engine) MoveFolder(ctx context.Context, id int64, delta int) error {
	return e.changedFolders(e.st.MoveFolder(ctx, id, delta))
}

// DeleteFolder removes a folder; the people stay.
func (e *Engine) DeleteFolder(ctx context.Context, id int64) error {
	return e.changedFolders(e.st.DeleteFolder(ctx, id))
}

// AddChatToFolder puts a chat in a folder: its person if it has one, else the chat by itself (a group).
func (e *Engine) AddChatToFolder(ctx context.Context, folderID int64, chat store.ChatRef) error {
	return e.changedFolders(e.st.AddChatToFolder(ctx, folderID, chat))
}

// RemoveChatFromFolder takes a chat, or its person, out of a folder.
func (e *Engine) RemoveChatFromFolder(ctx context.Context, folderID int64, chat store.ChatRef) error {
	return e.changedFolders(e.st.RemoveChatFromFolder(ctx, folderID, chat))
}

// AddToFolder puts a person in a folder. 0 is refused: a group is added by its chat.
func (e *Engine) AddToFolder(ctx context.Context, folderID, personID int64) error {
	return e.changedFolders(e.st.AddToFolder(ctx, folderID, personID))
}

// RemoveFromFolder takes a person out of a folder.
func (e *Engine) RemoveFromFolder(ctx context.Context, folderID, personID int64) error {
	return e.changedFolders(e.st.RemoveFromFolder(ctx, folderID, personID))
}

func (e *Engine) changedFolders(err error) error {
	if err == nil {
		e.foldersChanged()
	}
	return err
}
