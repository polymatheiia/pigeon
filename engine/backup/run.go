package backup

import (
	"bytes"
	"cmp"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"os"
	"slices"
	"strings"
	"time"
	"unicode/utf8"

	"pigeon/engine/sealed"
	"pigeon/engine/store"
)

var (
	// ErrNotBackupFolder means the folder has files but no backup header: nothing is written to it.
	ErrNotBackupFolder = errors.New("folder is not a backup folder")
	// ErrNoHeader means the folder has no backup yet; Setup makes one.
	ErrNoHeader = errors.New("folder has no backup")
)

const pieceMagic = "UMP1\n"

type pmedia struct {
	Kind       string `json:"kind"`
	Name       string `json:"name"`
	MIME       string `json:"mime"`
	Size       int64  `json:"size"`
	Width      int    `json:"width,omitempty"`
	Height     int    `json:"height,omitempty"`
	DurationMS int64  `json:"durationMS,omitempty"`
	Hash       string `json:"hash,omitempty"` // of the file in the backup, "" if it is not there
}

type pmsg struct {
	ID         string  `json:"id"`
	SenderID   string  `json:"senderID"`
	SenderName string  `json:"senderName"`
	Body       string  `json:"body"`
	TS         int64   `json:"ts"`
	FromMe     bool    `json:"fromMe"`
	Media      *pmedia `json:"media,omitempty"`

	// What the owner sees besides the text. An unsent message has no text and no file here, never the old ones.
	ReplyTo   string      `json:"replyTo,omitempty"`
	ReplyGone bool        `json:"replyGone,omitempty"`
	Edited    bool        `json:"edited,omitempty"`
	Unsent    bool        `json:"unsent,omitempty"`
	Reactions []preaction `json:"reactions,omitempty"`

	// A message that disappears, and when; without a time it had not started to run.
	Timed     bool  `json:"timed,omitempty"`
	ExpiresMS int64 `json:"expiresMS,omitempty"`
}

type preaction struct {
	EventID    string `json:"eventID"`
	SenderID   string `json:"senderID"`
	SenderName string `json:"senderName"`
	Emoji      string `json:"emoji"`
	FromMe     bool   `json:"fromMe"`
	TS         int64  `json:"ts"`
}

type monthPiece struct {
	Scope    string `json:"scope"`
	Chat     string `json:"chat"`
	Month    string `json:"month"`
	Messages []pmsg `json:"messages"`
}

type pchat struct {
	ID        string `json:"id"`
	Name      string `json:"name"`
	Network   string `json:"network"`
	AccountID string `json:"accountID"`
	IsGroup   bool   `json:"isGroup"`
}

type plink struct {
	Network string `json:"network"`
	ChatID  string `json:"chatID"`
	Group   string `json:"group"`
	// What the owner chose for the person; the same on every link of the group.
	Name       string `json:"name,omitempty"`
	PicNetwork string `json:"picNetwork,omitempty"`
	PicChat    string `json:"picChat,omitempty"`
}

type appPiece struct {
	Scope string            `json:"scope"`
	Chats []pchat           `json:"chats"`
	Links []plink           `json:"links"`
	Extra map[string]string `json:"extra"`

	Pins      []ppin       `json:"pins,omitempty"`
	Snoozes   []psnooze    `json:"snoozes,omitempty"`
	Scheduled []pscheduled `json:"scheduled,omitempty"`
	Folders   []pfolder    `json:"folders,omitempty"`
}

type index struct {
	Pieces  map[string][]string `json:"pieces"`          // logical name -> media hashes it uses
	Timed   []string            `json:"timed,omitempty"` // logical names of the pieces that hold messages that disappear
	Pending []string            `json:"pending"`         // files to delete that an earlier run could not
	DoneMS  int64               `json:"doneMS"`
}

func logicalMonth(chat, month string) string { return "chat/" + chat + "/" + month }
func logicalMedia(hash string) string        { return "m/" + hash }
func monthOf(ts int64) string                { return time.UnixMilli(ts).UTC().Format("2006-01") }

func linkKey(network, chatID string) string { return network + "\x00" + chatID }

func marshalPiece(v any) []byte {
	raw, _ := json.Marshal(v) // plain fields cannot fail
	return append([]byte(pieceMagic), raw...)
}

func unmarshalPiece(raw []byte, v any) error {
	rest, ok := bytes.CutPrefix(raw, []byte(pieceMagic))
	if !ok || json.Unmarshal(rest, v) != nil {
		return ErrDamaged
	}
	return nil
}

func digestOf(raw []byte) string {
	sum := sha256.Sum256(raw)
	return hex.EncodeToString(sum[:])
}

// Result says what a run did, in counts only.
type Result struct {
	Written int   `json:"written"`
	Deleted int   `json:"deleted"`
	DoneMS  int64 `json:"doneMS"` // when the run finished; 0 if it changed nothing and was not needed
}

// Setup makes the folder a backup folder with this passphrase, or, if it
// already is one, checks the passphrase against it. It returns the master key,
// which the app keeps protected. A folder with other files is refused, and so is
// a weak passphrase for a new one.
func Setup(f Folder, passphrase, tmp string) ([]byte, error) {
	return setup(f, passphrase, tmp, defaultKDF)
}

// weak reports whether a passphrase is short or repeats a few characters. It
// cannot tell a known phrase from a random one.
func weak(passphrase string) bool {
	seen := map[rune]bool{}
	for _, r := range passphrase {
		seen[r] = true
	}
	return utf8.RuneCountInString(passphrase) < 12 || len(seen) < 6
}

func setup(f Folder, passphrase, tmp string, p kdf) ([]byte, error) {
	if err := os.MkdirAll(tmp, 0o700); err != nil {
		return nil, err
	}
	names, err := listNames(f)
	if err != nil {
		return nil, err
	}
	if names[HeaderName] {
		raw, err := getBytes(f, HeaderName, tmp)
		if err != nil {
			return nil, err
		}
		_, keys, err := OpenHeader(raw, passphrase)
		if err != nil {
			return nil, err
		}
		return keys.Master(), nil
	}
	if len(names) > 0 {
		return nil, ErrNotBackupFolder
	}
	if weak(passphrase) {
		return nil, ErrWeakPassphrase
	}
	h, keys, err := newHeader(passphrase, p)
	if err != nil {
		return nil, err
	}
	if err = putBytes(f, HeaderName, h.Marshal(), tmp); err != nil {
		return nil, err
	}
	return keys.Master(), nil
}

func getBytes(f Folder, name, tmp string) ([]byte, error) { return getBytesUpTo(f, name, tmp, -1) }

// errTooLarge means a file is larger than the caller will read.
var errTooLarge = errors.New("file too large")

// getBytesUpTo is getBytes, but a file larger than max (when max is not negative)
// is not read into memory.
func getBytesUpTo(f Folder, name, tmp string, max int64) ([]byte, error) {
	dst, err := os.CreateTemp(tmp, "get-*")
	if err != nil {
		return nil, err
	}
	dst.Close()
	defer os.Remove(dst.Name())
	if err = f.Get(name, dst.Name()); err != nil {
		return nil, err
	}
	if info, err := os.Stat(dst.Name()); err != nil {
		return nil, err
	} else if max >= 0 && info.Size() > max {
		return nil, errTooLarge
	}
	return os.ReadFile(dst.Name())
}

func putBytes(f Folder, name string, data []byte, tmp string) error {
	src, err := os.CreateTemp(tmp, "put-*")
	if err != nil {
		return err
	}
	defer os.Remove(src.Name())
	if _, err = src.Write(data); err != nil {
		src.Close()
		return err
	}
	if err = src.Close(); err != nil {
		return err
	}
	return f.Put(name, src.Name())
}

// name is the file of a logical piece. A scope keeps the pieces of one store
// apart from those of another in the same folder.
func (r *runner) name(logical string) string {
	if r.scope != "" {
		logical = r.scope + "\x1f" + logical
	}
	return r.keys.Name(logical)
}

func (r *runner) putSealed(logical string, plain []byte) error {
	name := r.name(logical)
	sealed, err := r.keys.sealBytes(plain, name)
	if err != nil {
		return err
	}
	return putBytes(r.folder, name, sealed, r.tmp)
}

func (r *runner) putMedia(hash, path string) error {
	name := r.name(logicalMedia(hash))
	src, err := r.files.Open(path)
	if err != nil {
		return err
	}
	defer src.Close()
	out, err := os.CreateTemp(r.tmp, "media-*")
	if err != nil {
		return err
	}
	defer os.Remove(out.Name())
	if err = r.keys.seal(out, src, name); err != nil {
		out.Close()
		return err
	}
	if err = out.Close(); err != nil {
		return err
	}
	return r.folder.Put(name, out.Name())
}

func (r *runner) getPiece(logical string, v any) (found bool, err error) {
	name := r.name(logical)
	if !r.names[name] {
		return false, nil
	}
	sealed, err := getBytes(r.folder, name, r.tmp)
	if err != nil {
		return false, err
	}
	plain, err := r.keys.openBytes(sealed, name)
	if err != nil {
		return false, err
	}
	return true, unmarshalPiece(plain, v)
}

type runner struct {
	keepTimed bool
	st        *store.Store
	folder    Folder
	files     *sealed.Box // opens the store's files
	keys      *Keys
	header    Header
	tmp       string
	scope     string
	names     map[string]bool
	now       func() time.Time
}

// Run brings the folder up to date with the store. master is the key Setup
// returned, extra the app's own data by key and scope the name of the store
// among the stores that share the folder ("" for one). Nothing is removed from the
// backup because the store lacks it, only because the store deleted it. Calls
// must not overlap.
func Run(ctx context.Context, st *store.Store, f Folder, master []byte, extra map[string]string, tmpRoot, scope string) (Result, error) {
	return run(ctx, job{st: st, folder: f, master: master, extra: extra, tmpRoot: tmpRoot, scope: scope, now: time.Now})
}

// RunWithTimed is Run that also keeps the messages that disappear, until their time. Run leaves them out, and takes
// out what an earlier run kept.
func RunWithTimed(ctx context.Context, st *store.Store, f Folder, master []byte, extra map[string]string, tmpRoot, scope string) (Result, error) {
	return run(ctx, job{st: st, folder: f, master: master, extra: extra, tmpRoot: tmpRoot, scope: scope, now: time.Now, keepTimed: true})
}

// job is one run's arguments: those of Run, the clock and whether it is
// RunWithTimed.
type job struct {
	st             *store.Store
	folder         Folder
	master         []byte
	extra          map[string]string
	tmpRoot, scope string
	now            func() time.Time
	keepTimed      bool
}

func run(ctx context.Context, j job) (res Result, err error) {
	if err = os.MkdirAll(j.tmpRoot, 0o700); err != nil {
		return res, err
	}
	tmp, err := os.MkdirTemp(j.tmpRoot, "run-")
	if err != nil {
		return res, err
	}
	defer os.RemoveAll(tmp)
	r := &runner{st: j.st, files: j.st.Files(), folder: j.folder, tmp: tmp, scope: j.scope, now: j.now, keepTimed: j.keepTimed}
	if r.names, err = listNames(j.folder); err != nil {
		return res, err
	}
	if !r.names[HeaderName] {
		if len(r.names) > 0 {
			return res, ErrNotBackupFolder
		}
		return res, ErrNoHeader
	}
	raw, err := getBytes(j.folder, HeaderName, tmp)
	if err != nil {
		return res, err
	}
	if r.header, r.keys, err = OpenHeaderWithMaster(raw, j.master); err != nil {
		return res, err
	}
	return r.run(ctx, j.extra)
}

// heldHook is for tests: it is told how many messages a run holds at once.
var heldHook = func(int) {}

type dbMsg struct {
	chat string
	pmsg
	path string
}

func (r *runner) run(ctx context.Context, extra map[string]string) (res Result, err error) {
	st := r.st
	notes, err := st.Tombstones(ctx)
	if err != nil {
		return res, err
	}
	rows, err := st.ExportApp(ctx)
	if err != nil {
		return res, err
	}
	chats, links := wireChats(rows.Chats), wireLinks(rows.Links)
	months, err := st.ExportMonths(ctx)
	if err != nil {
		return res, err
	}

	var old index
	haveIndex, err := r.getPiece("index", &old)
	// A read that failed says nothing about what is in the file: only real damage is written over.
	if err != nil && !errors.Is(err, ErrDamaged) {
		return res, err
	}
	indexDamaged := err != nil || (!haveIndex && len(r.names) > 1)
	if indexDamaged {
		old = index{}
	}

	deletedChat := map[string]bool{}
	deletedMsg := map[string]bool{}
	deletedLink := map[string]bool{}
	dirty := map[string]bool{} // logical pieces that must be rewritten
	for _, n := range notes {
		switch n.Kind {
		case "chat":
			deletedChat[n.ID] = true
		case "msg":
			deletedMsg[n.ID] = true
			dirty[logicalMonth(n.ChatID, monthOf(n.TS))] = true
		case "link":
			deletedLink[n.ID] = true
		}
	}

	// These may hold a message whose time has run out, or one that is not to be kept any more.
	for _, l := range old.Timed {
		dirty[l] = true
	}

	// Pieces by chat and month, from the store.
	// Their messages are read one piece at a time.
	inStore := map[string]store.ChatMonth{}
	for _, cm := range months {
		inStore[logicalMonth(cm.ChatID, cm.Month)] = cm
	}
	// A chat that was deleted and has come back starts over: its old pieces are not merged.
	pieces := slices.Sorted(mapKeys(inStore))
	for l := range dirty {
		if !slices.Contains(pieces, l) {
			pieces = append(pieces, l)
		}
	}
	for c := range deletedChat {
		for l := range old.Pieces {
			if strings.HasPrefix(l, "chat/"+c+"/") && !slices.Contains(pieces, l) {
				pieces = append(pieces, l)
				dirty[l] = true
			}
		}
	}

	next := index{Pieces: map[string][]string{}, DoneMS: r.now().UnixMilli()}
	for l, hashes := range old.Pieces {
		next.Pieces[l] = hashes
	}
	state, err := st.BackupState(ctx, r.header.FolderID)
	if err != nil {
		return res, err
	}
	newState := map[string]string{}
	mediaPath := map[string]string{}

	nowMS := r.now().UnixMilli()
	// One whose time has not started (0) is left out too: a restore would drop it.
	leave := func(m pmsg) bool { return m.Timed && (!r.keepTimed || m.ExpiresMS <= nowMS) }
	for _, l := range pieces {
		// A stop from the app ends the run between two pieces, whatever the piece needs from the store.
		if err = ctx.Err(); err != nil {
			return res, err
		}
		chat, month := splitMonth(l)
		var dbPart []dbMsg
		left := map[string]bool{} // messages of the store that the backup must not hold
		if cm, ok := inStore[l]; ok {
			if err = st.ExportMonth(ctx, cm, func(m store.MessageRow) error {
				if wired := wireMessage(m); leave(wired.pmsg) {
					left[m.ID] = true
				} else {
					dbPart = append(dbPart, wired)
				}
				return nil
			}); err != nil {
				return res, err
			}
		}
		heldHook(len(dbPart))
		digest := dbDigest(dbPart)
		if !indexDamaged && !dirty[l] && !deletedChat[chat] && state[l] == digest && r.names[r.name(l)] {
			continue
		}
		var prior monthPiece
		priorFound := false
		// A piece whose delete is still pending belongs to a chat that was deleted: it is not merged.
		if !deletedChat[chat] && !slices.Contains(old.Pending, r.name(l)) {
			var err error
			if priorFound, err = r.getPiece(l, &prior); err != nil {
				if !errors.Is(err, ErrDamaged) {
					return res, err
				}
				prior = monthPiece{} // a damaged piece cannot be merged: what the store has replaces it
			}
		}
		merged := map[string]pmsg{}
		for _, m := range prior.Messages {
			if !deletedMsg[m.ID] && !left[m.ID] && !leave(m) {
				merged[m.ID] = m
			}
		}
		for _, m := range dbPart {
			pm := m.pmsg
			if pm.Media != nil {
				kept := merged[pm.ID].Media
				hash, herr := r.mediaHash(m, kept, mediaPath)
				if herr != nil {
					return res, herr
				}
				pm.Media.Hash = hash
			}
			merged[pm.ID] = pm
		}
		list := make([]pmsg, 0, len(merged))
		for _, m := range merged {
			list = append(list, m)
		}
		slices.SortFunc(list, func(a, b pmsg) int {
			if a.TS != b.TS {
				return cmp.Compare(a.TS, b.TS)
			}
			return strings.Compare(a.ID, b.ID)
		})
		if len(list) == 0 {
			delete(next.Pieces, l)
			continue
		}
		if slices.ContainsFunc(list, func(m pmsg) bool { return m.Timed }) {
			next.Timed = append(next.Timed, l)
		}
		var hashes []string
		for _, m := range list {
			if m.Media != nil && m.Media.Hash != "" {
				hashes = append(hashes, m.Media.Hash)
			}
		}
		slices.Sort(hashes)
		next.Pieces[l] = slices.Compact(hashes)
		for _, h := range next.Pieces[l] {
			path, ok := mediaPath[h]
			if !ok || r.names[r.name(logicalMedia(h))] {
				continue
			}
			if err = r.putMedia(h, path); err != nil {
				return res, err
			}
			r.names[r.name(logicalMedia(h))] = true
			res.Written++
		}
		plain := marshalPiece(monthPiece{Scope: r.scope, Chat: chat, Month: month, Messages: list})
		if priorFound && bytes.Equal(plain, marshalPiece(prior)) {
			newState[l] = digest
			continue
		}
		if err = r.putSealed(l, plain); err != nil {
			return res, err
		}
		res.Written++
		newState[l] = digest
	}
	return r.finish(ctx, res, finishing{
		haveIndex: haveIndex && !indexDamaged, old: old, next: next, notes: notes, chats: chats, links: links, rows: rows,
		deletedChat: deletedChat, deletedLink: deletedLink, extra: extra, state: state, newState: newState,
	})
}

func mapKeys[K comparable, V any](m map[K]V) func(func(K) bool) {
	return func(yield func(K) bool) {
		for k := range m {
			if !yield(k) {
				return
			}
		}
	}
}

func splitMonth(logical string) (chat, month string) {
	rest := strings.TrimPrefix(logical, "chat/")
	i := strings.LastIndex(rest, "/")
	return rest[:i], rest[i+1:]
}

func dbDigest(msgs []dbMsg) string {
	h := sha256.New()
	slices.SortFunc(msgs, func(a, b dbMsg) int { return strings.Compare(a.ID, b.ID) })
	for _, m := range msgs {
		raw, _ := json.Marshal([]any{m.pmsg, m.path})
		h.Write(raw)
	}
	return hex.EncodeToString(h.Sum(nil))
}

func fileHash(files *sealed.Box, path string) (string, error) {
	f, err := files.Open(path)
	if err != nil {
		return "", err
	}
	defer f.Close()
	h := sha256.New()
	if _, err = io.Copy(h, f); err != nil {
		return "", err
	}
	return hex.EncodeToString(h.Sum(nil)), nil
}

// mediaHash is the hash of the message's cached file. A file the app no longer
// has keeps the hash the backup already had.
func (r *runner) mediaHash(m dbMsg, kept *pmedia, paths map[string]string) (string, error) {
	if m.path == "" {
		if kept != nil {
			return kept.Hash, nil
		}
		return "", nil
	}
	if kept != nil && kept.Hash != "" && kept.Size == m.Media.Size && r.names[r.name(logicalMedia(kept.Hash))] {
		if _, err := os.Stat(m.path); err == nil {
			paths[kept.Hash] = m.path
		}
		return kept.Hash, nil
	}
	hash, err := fileHash(r.files, m.path)
	if os.IsNotExist(err) {
		if kept != nil {
			return kept.Hash, nil
		}
		return "", nil
	}
	if err != nil {
		return "", err
	}
	paths[hash] = m.path
	return hash, nil
}

// finishing is what a run has worked out when it comes to the app piece, the index and the clean-up.
type finishing struct {
	haveIndex bool
	old, next index
	notes     []store.Tombstone
	chats     []pchat
	links     []plink
	rows      store.AppRows
	// deletedChat and deletedLink are the chats and links the owner deleted since the last run.
	deletedChat, deletedLink map[string]bool
	extra                    map[string]string
	state, newState          map[string]string
}

func (r *runner) finish(ctx context.Context, res Result, f finishing) (Result, error) {
	haveIndex, old, next, notes, chats, links := f.haveIndex, f.old, f.next, f.notes, f.chats, f.links
	deletedChat, deletedLink, extra, state, newState := f.deletedChat, f.deletedLink, f.extra, f.state, f.newState
	// The app piece: what the store has, over what the backup had for chats the store lacks.
	var prior appPiece
	priorFound, err := r.getPiece("app", &prior)
	if err != nil && !errors.Is(err, ErrDamaged) {
		return res, err
	}
	if err != nil {
		prior, priorFound = appPiece{}, false
	}
	app := appPiece{Scope: r.scope, Extra: map[string]string{}}
	have := map[string]bool{}
	for _, c := range chats {
		have[c.ID] = true
		app.Chats = append(app.Chats, c)
	}
	for _, c := range prior.Chats {
		if !have[c.ID] && !deletedChat[c.ID] {
			app.Chats = append(app.Chats, c)
		}
	}
	slices.SortFunc(app.Chats, func(a, b pchat) int { return strings.Compare(a.ID, b.ID) })
	haveLink := map[string]bool{}
	for _, l := range links {
		haveLink[linkKey(l.Network, l.ChatID)] = true
	}
	app.Links = links
	for _, l := range prior.Links {
		k := linkKey(l.Network, l.ChatID)
		if l.Network == store.NetworkSMS || haveLink[k] || haveLink[l.Group] || deletedLink[k] || deletedChat[l.ChatID] {
			continue
		}
		app.Links = append(app.Links, l)
	}
	slices.SortFunc(app.Links, func(a, b plink) int {
		return strings.Compare(linkKey(a.Network, a.ChatID), linkKey(b.Network, b.ChatID))
	})
	r.organising(&app, prior, f.rows, len(chats) == 0)
	for k, v := range prior.Extra {
		app.Extra[k] = v
	}
	for k, v := range extra {
		app.Extra[k] = v
	}
	appPlain := marshalPiece(app)
	appDigest := digestOf(appPlain)
	if priorFound && bytes.Equal(appPlain, marshalPiece(prior)) {
		newState["app"] = appDigest
	} else if state["app"] != appDigest || !r.names[r.name("app")] {
		if err := r.putSealed("app", appPlain); err != nil {
			return res, err
		}
		res.Written++
		newState["app"] = appDigest
	}
	next.Pieces["app"] = nil

	// Files that no piece uses any more, and the ones an earlier run could not delete.
	used := map[string]bool{}
	for _, hashes := range next.Pieces {
		for _, h := range hashes {
			used[h] = true
		}
	}
	var drop []string
	for l, hashes := range old.Pieces {
		if _, ok := next.Pieces[l]; !ok {
			drop = append(drop, r.name(l))
		}
		for _, h := range hashes {
			if !used[h] {
				drop = append(drop, r.name(logicalMedia(h)))
			}
		}
	}
	drop = append(drop, old.Pending...)
	// A name this run wrote or still refers to is not deleted, whatever an earlier run left pending.
	live := map[string]bool{r.name("app"): true, r.name("index"): true, HeaderName: true}
	for l, hashes := range next.Pieces {
		live[r.name(l)] = true
		for _, h := range hashes {
			live[r.name(logicalMedia(h))] = true
		}
	}
	drop = slices.DeleteFunc(drop, func(n string) bool { return live[n] })
	drop = slices.Compact(slices.Sorted(slices.Values(drop)))
	next.Pending = drop
	slices.Sort(next.Timed)
	if unchanged := haveIndex && slices.Equal(old.Pending, next.Pending) && samePieces(old.Pieces, next.Pieces) && slices.Equal(old.Timed, next.Timed); unchanged {
		next.DoneMS = old.DoneMS
	} else {
		if err := r.putSealed("index", marshalPiece(next)); err != nil {
			return res, err
		}
		res.Written++
	}
	var failed []string
	for _, name := range drop {
		if err := r.folder.Delete(name); err != nil {
			failed = append(failed, name)
			continue
		}
		res.Deleted++
	}
	if len(drop) > 0 {
		next.Pending = failed
		if err := r.putSealed("index", marshalPiece(next)); err != nil {
			return res, err
		}
	}
	if err := r.st.SetBackupState(ctx, r.header.FolderID, newState); err != nil {
		return res, err
	}
	if err := r.st.ClearTombstones(ctx, len(notes)); err != nil {
		return res, err
	}
	res.DoneMS = r.now().UnixMilli()
	return res, nil
}

func samePieces(a, b map[string][]string) bool {
	if len(a) != len(b) {
		return false
	}
	for k, v := range a {
		w, ok := b[k]
		if !ok || !slices.Equal(v, w) {
			return false
		}
	}
	return true
}
