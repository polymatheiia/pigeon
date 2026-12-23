package backup

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"time"

	"pigeon/engine/store"
)

// ErrNeedsConfirm means the store already has chats and the restore was not
// confirmed. Nothing was changed.
var ErrNeedsConfirm = errors.New("the store has chats: confirm to merge the backup into them")

const maxScanSize = 32 << 20 // a piece found without the index is not larger than this

// Restored says what a restore did. It holds counts and the host's data, never message text.
type Restored struct {
	Chats    int               `json:"chats"`
	Folders  int               `json:"folders"`
	Messages int               `json:"messages"`
	Files    int               `json:"files"`
	Missing  []string          `json:"missing"` // pieces the index lists that are not in the folder
	Damaged  []string          `json:"damaged"` // pieces that did not open
	Extra    map[string]string `json:"extra"`
}

// StoppedError says a restore stopped after some pieces were committed. What it holds is
// counts only; Err is the cause. Running the restore again finishes the rest.
type StoppedError struct {
	Months, OfMonths       int // chat-months committed, and found in the backup
	Chats, Messages, Files int // what the committed pieces added
	Err                    error
}

func (e *StoppedError) Error() string {
	return fmt.Sprintf("restored %d of %d months (%d chats, %d messages, %d files); run it again to finish: %v",
		e.Months, e.OfMonths, e.Chats, e.Messages, e.Files, e.Err)
}

func (e *StoppedError) Unwrap() error { return e.Err }

// Restore adds what the backup holds to the store, files to mediaDir. It only
// adds: what the store already has, a live edit or link, stays. It touches no
// login, and no message it restores is ever sent. A store with chats needs confirm.
func Restore(ctx context.Context, st *store.Store, f Folder, passphrase, mediaDir, tmpRoot, scope string, confirm bool) (Restored, error) {
	return restore(ctx, st, f, func(raw []byte) (*Keys, error) {
		_, keys, err := OpenHeader(raw, passphrase)
		return keys, err
	}, mediaDir, tmpRoot, scope, confirm)
}

// RestoreWithKey is Restore for a phone that already holds the backup's key (from its setup or an earlier
// restore): an account added later is restored without the passphrase being typed again.
func RestoreWithKey(ctx context.Context, st *store.Store, f Folder, master []byte, mediaDir, tmpRoot, scope string, confirm bool) (Restored, error) {
	return restore(ctx, st, f, func(raw []byte) (*Keys, error) {
		_, keys, err := OpenHeaderWithMaster(raw, master)
		return keys, err
	}, mediaDir, tmpRoot, scope, confirm)
}

func restore(ctx context.Context, st *store.Store, f Folder, open func(raw []byte) (*Keys, error), mediaDir, tmpRoot, scope string, confirm bool) (res Restored, err error) {
	res.Extra = map[string]string{}
	if err = os.MkdirAll(tmpRoot, 0o700); err != nil {
		return res, err
	}
	tmp, err := os.MkdirTemp(tmpRoot, "restore-")
	if err != nil {
		return res, err
	}
	defer os.RemoveAll(tmp)
	names, err := listNames(f)
	if err != nil {
		return res, err
	}
	if !names[HeaderName] {
		if len(names) > 0 {
			return res, ErrNotBackupFolder
		}
		return res, ErrNoHeader
	}
	raw, err := getBytes(f, HeaderName, tmp)
	if err != nil {
		return res, err
	}
	keys, err := open(raw)
	if err != nil {
		return res, err
	}
	r := &runner{folder: f, keys: keys, tmp: tmp, scope: scope, names: names}
	live, err := st.Chats(ctx)
	if err != nil {
		return res, err
	}
	if len(live) > 0 && !confirm {
		return res, ErrNeedsConfirm
	}

	var months []monthPiece
	var app appPiece
	var idx index
	haveIndex, ierr := r.getPiece("index", &idx)
	if ierr == nil && haveIndex {
		for _, l := range slices.Sorted(mapKeys(idx.Pieces)) {
			if !names[r.name(l)] {
				res.Missing = append(res.Missing, l)
				continue
			}
			if l == "app" {
				if _, err = r.getPiece(l, &app); err != nil {
					res.Damaged = append(res.Damaged, l)
				}
				continue
			}
			var p monthPiece
			if _, err = r.getPiece(l, &p); err != nil {
				res.Damaged = append(res.Damaged, l)
				continue
			}
			months = append(months, p)
		}
	} else {
		// The index is gone or damaged: read every small file and keep what opens as a piece.
		if ierr != nil {
			res.Damaged = append(res.Damaged, "index")
		}
		for _, name := range slices.Sorted(mapKeys(names)) {
			if name == HeaderName || name == r.name("index") {
				continue
			}
			sealed, gerr := getBytesUpTo(f, name, tmp, maxScanSize)
			if gerr != nil {
				continue
			}
			plain, oerr := keys.openBytes(sealed, name)
			if oerr != nil {
				res.Damaged = append(res.Damaged, "unknown piece")
				continue
			}
			var p monthPiece
			var a appPiece
			if strings.HasPrefix(string(plain), pieceMagic) && unmarshalPiece(plain, &p) == nil && p.Chat != "" && p.Scope == scope {
				months = append(months, p)
			} else if strings.HasPrefix(string(plain), pieceMagic) && unmarshalPiece(plain, &a) == nil && a.Extra != nil && a.Scope == scope {
				app = a
			}
		}
	}

	// A message whose time has run out stays gone, and so does one whose time never started: nothing here would end it.
	for i := range months {
		months[i].Messages = slices.DeleteFunc(months[i].Messages, func(m pmsg) bool {
			return m.Timed && m.ExpiresMS <= time.Now().UnixMilli()
		})
	}

	// Files first: a message is stored with the path of a file that is already there.
	paths := map[string]string{}
	if err = os.MkdirAll(mediaDir, 0o700); err != nil {
		return res, err
	}
	for _, p := range months {
		for _, m := range p.Messages {
			if m.Media == nil || m.Media.Hash == "" || paths[m.Media.Hash] != "" {
				continue
			}
			path, state, ferr := r.restoreFile(m.Media.Hash, mediaDir)
			if ferr != nil {
				return res, ferr
			}
			if state != fileOK {
				if state == fileMissing {
					res.Missing = append(res.Missing, "media file")
				} else {
					res.Damaged = append(res.Damaged, "media file")
				}
				continue
			}
			paths[m.Media.Hash] = path
		}
	}

	// The app piece first, so that every chat is there when its messages come. Each piece is its own
	// transaction: a restore that stops halfway has added whole pieces, and a second one finishes it.
	stopped := func(done int, cause error) error {
		return &StoppedError{Months: done, OfMonths: len(months), Chats: res.Chats, Messages: res.Messages, Files: res.Files, Err: cause}
	}
	counted, err := st.ImportApp(ctx, importApp(app))
	if err != nil {
		return res, stopped(0, err)
	}
	res.Chats += counted.Chats
	res.Folders += counted.Folders
	for done, p := range months {
		msgs := make([]store.MessageRow, 0, len(p.Messages))
		for _, m := range p.Messages {
			msgs = append(msgs, importMessage(p.Chat, m, paths))
		}
		counted, err = st.ImportMessages(ctx, p.Chat, msgs)
		if err != nil {
			// This piece is rolled back, so the files of messages it would have unsent are still wanted.
			return res, stopped(done, err)
		}
		res.Messages += counted.Messages
		res.Files += counted.Files
		removeFiles(counted.Orphaned)
	}
	for k, v := range app.Extra {
		res.Extra[k] = v
	}
	return res, nil
}

// importApp and importMessage map the wire structs of a piece to the store's rows.
func importApp(app appPiece) store.ImportApp {
	out := store.ImportApp{}
	for _, c := range app.Chats {
		out.Chats = append(out.Chats, store.ChatRow{ID: c.ID, Name: c.Name, Network: c.Network, AccountID: c.AccountID, IsGroup: c.IsGroup})
	}
	groups := map[string]*store.LinkGroup{}
	for _, l := range app.Links {
		g := groups[l.Group]
		if g == nil {
			// What the owner chose is the same on every link of the group; the first one speaks for it.
			g = &store.LinkGroup{Name: l.Name, PicNetwork: l.PicNetwork, PicChat: l.PicChat}
			groups[l.Group] = g
		}
		g.Chats = append(g.Chats, store.ChatRef{Network: l.Network, ChatID: l.ChatID})
	}
	for _, label := range slices.Sorted(mapKeys(groups)) {
		out.Groups = append(out.Groups, *groups[label])
	}
	for _, p := range app.Pins {
		out.Pins = append(out.Pins, store.ChatRef{Network: p.Network, ChatID: p.ChatID})
	}
	for _, n := range app.Snoozes {
		out.Snoozes = append(out.Snoozes, store.SnoozeRow{Network: n.Network, ChatID: n.ChatID, UntilMS: n.UntilMS, Woken: n.Woken, Reminded: n.Reminded})
	}
	for _, f := range app.Folders {
		row := store.FolderRow{Name: f.Name, Icon: f.Icon, Rules: store.FolderRules{Networks: f.Rules.Networks, GroupsOnly: f.Rules.GroupsOnly,
			UnreadOnly: f.Rules.UnreadOnly, Requests: f.Rules.Requests, ExcludeMuted: f.Rules.ExcludeMuted}}
		for _, p := range f.People {
			person := store.FolderPersonRow{Excluded: p.Excluded}
			for _, c := range p.Chats {
				person.Chats = append(person.Chats, store.ChatRef{Network: c.Network, ChatID: c.ChatID})
			}
			row.People = append(row.People, person)
		}
		out.Folders = append(out.Folders, row)
	}
	for _, m := range app.Scheduled {
		out.Scheduled = append(out.Scheduled, store.Scheduled{ID: m.ID, Network: m.Network, ChatID: m.ChatID, Body: m.Body,
			SendAtMS: m.SendAtMS, State: m.State, Detail: m.Detail, Notified: m.Notified, CreatedMS: m.CreatedMS})
	}
	return out
}

func importMessage(chat string, m pmsg, paths map[string]string) store.MessageRow {
	out := store.MessageRow{ChatID: chat, ID: m.ID, SenderID: m.SenderID, SenderName: m.SenderName, Body: m.Body, TimestampMS: m.TS,
		FromMe: m.FromMe, ReplyTo: m.ReplyTo, ReplyGone: m.ReplyGone, Edited: m.Edited, Unsent: m.Unsent, Timed: m.Timed, ExpiresMS: m.ExpiresMS}
	if m.Media != nil {
		out.Media = &store.MediaRow{Kind: m.Media.Kind, Name: m.Media.Name, MIME: m.Media.MIME, Size: m.Media.Size,
			Width: m.Media.Width, Height: m.Media.Height, DurationMS: m.Media.DurationMS, Path: paths[m.Media.Hash]}
	}
	for _, r := range m.Reactions {
		out.Reactions = append(out.Reactions, store.ReactionRow{EventID: r.EventID, SenderID: r.SenderID, SenderName: r.SenderName,
			Emoji: r.Emoji, FromMe: r.FromMe, TimestampMS: r.TS})
	}
	return out
}

const (
	fileOK = iota
	fileMissing
	fileDamaged
)

// restoreFile decrypts the file with this hash into dir and checks the hash.
// state says whether it is there, missing or damaged.
func (r *runner) restoreFile(hash, dir string) (path string, state int, err error) {
	// The hash names a file: only a SHA-256 in hex is used as one.
	if len(hash) != 64 || strings.Trim(hash, "0123456789abcdef") != "" {
		return "", fileDamaged, nil
	}
	name := r.name(logicalMedia(hash))
	if !r.names[name] {
		return "", fileMissing, nil
	}
	path = filepath.Join(dir, "restored-"+hash[:32])
	if _, serr := os.Stat(path); serr == nil {
		if got, herr := fileHash(path); herr == nil && got == hash {
			return path, fileOK, nil
		}
	}
	sealed, err := os.CreateTemp(r.tmp, "file-*")
	if err != nil {
		return "", fileDamaged, err
	}
	sealed.Close()
	defer os.Remove(sealed.Name())
	if err = r.folder.Get(name, sealed.Name()); err != nil {
		return "", fileMissing, nil
	}
	in, err := os.Open(sealed.Name())
	if err != nil {
		return "", fileDamaged, err
	}
	defer in.Close()
	partial := path + ".part"
	out, err := os.OpenFile(partial, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return "", fileDamaged, err
	}
	h := sha256.New()
	oerr := r.keys.open(io.MultiWriter(out, h), in, name)
	cerr := out.Close()
	if oerr != nil || cerr != nil || hex.EncodeToString(h.Sum(nil)) != hash {
		os.Remove(partial)
		return "", fileDamaged, nil
	}
	if err = os.Rename(partial, path); err != nil {
		os.Remove(partial)
		return "", fileDamaged, err
	}
	return path, fileOK, nil
}
