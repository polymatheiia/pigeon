package store

import (
	"context"
	"database/sql"
	"encoding/json"
	"errors"
	"strings"

	"go.mau.fi/util/dbutil"
)

var (
	// ErrNoFolder means a folder does not exist.
	ErrNoFolder = errors.New("no such folder")
	// ErrFolderName means a folder was given no name.
	ErrFolderName = errors.New("a folder needs a name")
	// ErrFolderReserved means the name is the tab bar's own: "All".
	ErrFolderReserved = errors.New("a folder cannot be named All")
	// ErrFolderExists means another folder has the name.
	ErrFolderExists = errors.New("a folder with that name exists")
)

// FolderRules say which people a folder takes in besides those added by hand.
// All that are set must hold. ExcludeMuted is not a way in: it keeps muted
// people out of the folder however they came.
type FolderRules struct {
	// Networks takes a person with a chat on one of these networks.
	Networks []string `json:"networks"`
	// GroupsOnly takes groups.
	GroupsOnly bool `json:"groupsOnly"`
	// UnreadOnly takes people with something unread.
	UnreadOnly bool `json:"unreadOnly"`
	// Requests takes message requests, which no other folder shows.
	Requests bool `json:"requests"`
	// ExcludeMuted leaves out people whose chats are all muted.
	ExcludeMuted bool `json:"excludeMuted"`
}

// Admits reports whether the rules take anyone in by themselves.
func (r FolderRules) Admits() bool {
	return len(r.Networks) > 0 || r.GroupsOnly || r.UnreadOnly || r.Requests
}

// Folder is a named group of people. Position counts from 0 with no gaps.
type Folder struct {
	ID       int64       `json:"id"`
	Name     string      `json:"name"`
	Icon     string      `json:"icon"`
	Position int         `json:"position"`
	Rules    FolderRules `json:"rules"`
}

// FolderMember says a person was added to a folder by hand, or, if Excluded,
// was taken out of a folder whose rules would have them.
type FolderMember struct {
	FolderID int64
	PersonID int64
	Excluded bool
}

func foldName(name string) string { return Fold(strings.TrimSpace(name)) }

// freeFolderName checks the name is not empty and no other folder has it.
func (s *Store) freeFolderName(ctx context.Context, name string, except int64) error {
	if foldName(name) == "" {
		return ErrFolderName
	}
	if foldName(name) == "all" {
		return ErrFolderReserved
	}
	all, err := s.Folders(ctx)
	if err != nil {
		return err
	}
	for _, f := range all {
		if f.ID != except && foldName(f.Name) == foldName(name) {
			return ErrFolderExists
		}
	}
	return nil
}

func rulesJSON(r FolderRules) string {
	raw, _ := json.Marshal(r) // plain fields cannot fail
	return string(raw)
}

// CreateFolder adds a folder after the others and returns its ID.
func (s *Store) CreateFolder(ctx context.Context, name, icon string, rules FolderRules) (id int64, err error) {
	err = s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		if err := s.freeFolderName(ctx, name, 0); err != nil {
			return err
		}
		return s.db.QueryRow(ctx, `INSERT INTO um_folder (name, icon, position, rules)
			SELECT $1, $2, COUNT(*), $3 FROM um_folder RETURNING id`,
			strings.TrimSpace(name), icon, rulesJSON(rules)).Scan(&id)
	})
	if err != nil {
		return 0, err
	}
	return id, nil
}

// Folders returns the folders in the order the owner set.
func (s *Store) Folders(ctx context.Context) ([]Folder, error) {
	rows, err := s.db.Query(ctx, "SELECT id, name, icon, position, rules FROM um_folder ORDER BY position, id")
	return dbutil.NewRowIterWithError(rows, func(r dbutil.Scannable) (f Folder, err error) {
		var rules string
		if err = r.Scan(&f.ID, &f.Name, &f.Icon, &f.Position, &rules); err != nil {
			return
		}
		// Rules the build cannot read count as none: the folder keeps its by-hand people.
		_ = json.Unmarshal([]byte(rules), &f.Rules)
		return
	}, err).AsList()
}

func (s *Store) checkFolder(ctx context.Context, id int64) error {
	var found bool
	if err := s.db.QueryRow(ctx, "SELECT EXISTS (SELECT 1 FROM um_folder WHERE id = $1)", id).Scan(&found); err != nil {
		return err
	}
	if !found {
		return ErrNoFolder
	}
	return nil
}

// RenameFolder sets the name and the icon of a folder.
func (s *Store) RenameFolder(ctx context.Context, id int64, name, icon string) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		if err := s.checkFolder(ctx, id); err != nil {
			return err
		}
		if err := s.freeFolderName(ctx, name, id); err != nil {
			return err
		}
		_, err := s.db.Exec(ctx, "UPDATE um_folder SET name = $2, icon = $3 WHERE id = $1", id, strings.TrimSpace(name), icon)
		return err
	})
}

// SetFolderRules replaces the rules of a folder. People added by hand stay.
func (s *Store) SetFolderRules(ctx context.Context, id int64, rules FolderRules) error {
	out, err := s.db.Exec(ctx, "UPDATE um_folder SET rules = $2 WHERE id = $1", id, rulesJSON(rules))
	if err != nil {
		return err
	}
	if n, _ := out.RowsAffected(); n == 0 {
		return ErrNoFolder
	}
	return nil
}

// MoveFolder swaps a folder with the one before it (delta below 0) or after
// it (above 0). At either end nothing changes.
func (s *Store) MoveFolder(ctx context.Context, id int64, delta int) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		if err := s.checkFolder(ctx, id); err != nil {
			return err
		}
		all, err := s.Folders(ctx)
		if err != nil {
			return err
		}
		from := -1
		for i, f := range all {
			if f.ID == id {
				from = i
			}
		}
		to := from
		switch {
		case delta < 0:
			to--
		case delta > 0:
			to++
		}
		if to < 0 || to >= len(all) || to == from {
			return nil
		}
		all[from], all[to] = all[to], all[from]
		return s.renumberFolders(ctx, all)
	})
}

func (s *Store) renumberFolders(ctx context.Context, all []Folder) error {
	for i, f := range all {
		if _, err := s.db.Exec(ctx, "UPDATE um_folder SET position = $2 WHERE id = $1", f.ID, i); err != nil {
			return err
		}
	}
	return nil
}

// DeleteFolder removes a folder and who was in it. The people stay.
func (s *Store) DeleteFolder(ctx context.Context, id int64) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		if err := s.checkFolder(ctx, id); err != nil {
			return err
		}
		if _, err := s.db.Exec(ctx, "DELETE FROM um_folder WHERE id = $1", id); err != nil {
			return err
		}
		all, err := s.Folders(ctx)
		if err != nil {
			return err
		}
		return s.renumberFolders(ctx, all)
	})
}

// AddToFolder puts a person in a folder by hand. It wins over an exclusion.
func (s *Store) AddToFolder(ctx context.Context, folderID, personID int64) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		if err := s.checkFolder(ctx, folderID); err != nil {
			return err
		}
		if err := s.checkPerson(ctx, personID); err != nil {
			return err
		}
		_, err := s.db.Exec(ctx, `INSERT INTO um_folder_person (folder_id, person_id, excluded) VALUES ($1, $2, false)
			ON CONFLICT (folder_id, person_id) DO UPDATE SET excluded = false`, folderID, personID)
		return err
	})
}

func (s *Store) checkPerson(ctx context.Context, personID int64) error {
	var found bool
	if err := s.db.QueryRow(ctx, "SELECT EXISTS (SELECT 1 FROM um_person WHERE id = $1)", personID).Scan(&found); err != nil {
		return err
	}
	if !found {
		return ErrNoPerson
	}
	return nil
}

// RemoveFromFolder takes a person out of a folder. In a folder whose rules
// would take them in, the row stays as an exclusion; in any other it goes.
func (s *Store) RemoveFromFolder(ctx context.Context, folderID, personID int64) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		var rules string
		if err := s.db.QueryRow(ctx, "SELECT rules FROM um_folder WHERE id = $1", folderID).Scan(&rules); err != nil {
			if errors.Is(err, sql.ErrNoRows) {
				return ErrNoFolder
			}
			return err
		}
		var r FolderRules
		_ = json.Unmarshal([]byte(rules), &r)
		if !r.Admits() {
			_, err := s.db.Exec(ctx, "DELETE FROM um_folder_person WHERE folder_id = $1 AND person_id = $2", folderID, personID)
			return err
		}
		if err := s.checkPerson(ctx, personID); err != nil {
			return err
		}
		_, err := s.db.Exec(ctx, `INSERT INTO um_folder_person (folder_id, person_id, excluded) VALUES ($1, $2, true)
			ON CONFLICT (folder_id, person_id) DO UPDATE SET excluded = true`, folderID, personID)
		return err
	})
}

// FolderMembers returns every by-hand row, by folder and then person.
func (s *Store) FolderMembers(ctx context.Context) ([]FolderMember, error) {
	rows, err := s.db.Query(ctx, "SELECT folder_id, person_id, excluded FROM um_folder_person ORDER BY folder_id, person_id")
	return dbutil.NewRowIterWithError(rows, func(r dbutil.Scannable) (m FolderMember, err error) {
		err = r.Scan(&m.FolderID, &m.PersonID, &m.Excluded)
		return
	}, err).AsList()
}

// copyPersonFolders puts person to in the folders of from, as from is: a chat
// split off a person stays where it was.
func (s *Store) copyPersonFolders(ctx context.Context, from, to int64) error {
	_, err := s.db.Exec(ctx, `INSERT INTO um_folder_person (folder_id, person_id, excluded)
		SELECT folder_id, $2, excluded FROM um_folder_person WHERE person_id = $1 ON CONFLICT DO NOTHING`, from, to)
	return err
}

// mergeFolders gives keep the folders of drop. A person added by hand on either
// side is in; left out on both, left out. The rows of drop go with the person.
func (s *Store) mergeFolders(ctx context.Context, keep, drop int64) error {
	_, err := s.db.Exec(ctx, `INSERT INTO um_folder_person (folder_id, person_id, excluded)
		SELECT folder_id, $1, excluded FROM um_folder_person WHERE person_id = $2
		ON CONFLICT (folder_id, person_id) DO UPDATE SET excluded = um_folder_person.excluded AND excluded.excluded`, keep, drop)
	return err
}

// FolderChatMember says a chat with no person was added to a folder by hand, or, if Excluded, taken
// out of one whose rules would take it in.
type FolderChatMember struct {
	FolderID int64
	Chat     ChatRef
	Excluded bool
}

// AddChatToFolder puts a chat in a folder by hand. A chat that has a person puts the person in; a
// chat with none (a group) is kept by its own key.
func (s *Store) AddChatToFolder(ctx context.Context, folderID int64, chat ChatRef) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		person, found, err := s.Person(ctx, chat.Network, chat.ChatID)
		if err != nil {
			return err
		}
		if found {
			return s.AddToFolder(ctx, folderID, person)
		}
		if err = s.checkFolder(ctx, folderID); err != nil {
			return err
		}
		_, err = s.db.Exec(ctx, `INSERT INTO um_folder_chat (folder_id, network, chat_id, excluded) VALUES ($1, $2, $3, false)
			ON CONFLICT (folder_id, network, chat_id) DO UPDATE SET excluded = false`, folderID, chat.Network, chat.ChatID)
		return err
	})
}

// RemoveChatFromFolder is RemoveFromFolder for a chat: of its person if it has one.
func (s *Store) RemoveChatFromFolder(ctx context.Context, folderID int64, chat ChatRef) error {
	return s.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		person, found, err := s.Person(ctx, chat.Network, chat.ChatID)
		if err != nil {
			return err
		}
		if found {
			return s.RemoveFromFolder(ctx, folderID, person)
		}
		var rules string
		if err = s.db.QueryRow(ctx, "SELECT rules FROM um_folder WHERE id = $1", folderID).Scan(&rules); err != nil {
			if errors.Is(err, sql.ErrNoRows) {
				return ErrNoFolder
			}
			return err
		}
		var r FolderRules
		_ = json.Unmarshal([]byte(rules), &r)
		if !r.Admits() {
			_, err = s.db.Exec(ctx, "DELETE FROM um_folder_chat WHERE folder_id = $1 AND network = $2 AND chat_id = $3",
				folderID, chat.Network, chat.ChatID)
			return err
		}
		_, err = s.db.Exec(ctx, `INSERT INTO um_folder_chat (folder_id, network, chat_id, excluded) VALUES ($1, $2, $3, true)
			ON CONFLICT (folder_id, network, chat_id) DO UPDATE SET excluded = true`, folderID, chat.Network, chat.ChatID)
		return err
	})
}

// FolderChatMembers returns every by-hand row of a chat with no person, by folder, network and chat.
func (s *Store) FolderChatMembers(ctx context.Context) ([]FolderChatMember, error) {
	rows, err := s.db.Query(ctx, "SELECT folder_id, network, chat_id, excluded FROM um_folder_chat ORDER BY folder_id, network, chat_id")
	return dbutil.NewRowIterWithError(rows, func(r dbutil.Scannable) (m FolderChatMember, err error) {
		err = r.Scan(&m.FolderID, &m.Chat.Network, &m.Chat.ChatID, &m.Excluded)
		return
	}, err).AsList()
}

// foldChatFolders moves the chat's own folder rows to its person: linking a chat does this. The
// person's own rows stay, but in by hand on either side wins over an exclusion.
func (s *Store) foldChatFolders(ctx context.Context, personID int64, ref ChatRef) error {
	_, err := s.db.Exec(ctx, `INSERT INTO um_folder_person (folder_id, person_id, excluded)
		SELECT folder_id, $1, excluded FROM um_folder_chat WHERE network = $2 AND chat_id = $3
		ON CONFLICT (folder_id, person_id) DO UPDATE SET excluded = um_folder_person.excluded AND excluded.excluded`,
		personID, ref.Network, ref.ChatID)
	return err
}

// giveChatFolders gives the chat, which is leaving the person, the person's folders as its own.
func (s *Store) giveChatFolders(ctx context.Context, personID int64, ref ChatRef) error {
	_, err := s.db.Exec(ctx, `INSERT INTO um_folder_chat (folder_id, network, chat_id, excluded)
		SELECT folder_id, $2, $3, excluded FROM um_folder_person WHERE person_id = $1 ON CONFLICT DO NOTHING`,
		personID, ref.Network, ref.ChatID)
	return err
}
