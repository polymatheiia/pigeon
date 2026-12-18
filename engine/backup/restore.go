package backup

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strings"

	"unifiedmessenger/engine/store"
)

// ErrNeedsConfirm means the store already has chats and the restore was not
// confirmed. Nothing was changed.
var ErrNeedsConfirm = errors.New("the store has chats: confirm to merge the backup into them")

const maxScanSize = 32 << 20 // a piece found without the index is not larger than this

// Restored says what a restore did. It holds counts and the host's data, never message text.
type Restored struct {
	Chats    int               `json:"chats"`
	Messages int               `json:"messages"`
	Files    int               `json:"files"`
	Missing  []string          `json:"missing"` // pieces the index lists that are not in the folder
	Damaged  []string          `json:"damaged"` // pieces that did not open
	Extra    map[string]string `json:"extra"`
}

// Restore adds what the backup holds to the store, files to mediaDir. It only
// adds: what the store already has, a live edit or link, stays. It touches no
// login, and no message it restores is ever sent. A store with chats needs confirm.
func Restore(ctx context.Context, st *store.Store, f Folder, passphrase, mediaDir, tmpRoot, scope string, confirm bool) (res Restored, err error) {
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
	_, keys, err := OpenHeader(raw, passphrase)
	if err != nil {
		return res, err
	}
	r := &runner{folder: f, keys: keys, tmp: tmp, scope: scope, names: names}
	var count int
	if err = st.DB().QueryRow(ctx, "SELECT COUNT(*) FROM um_chat").Scan(&count); err != nil {
		return res, err
	}
	if count > 0 && !confirm {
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
			sealed, gerr := getBytes(f, name, tmp)
			if gerr != nil || len(sealed) > maxScanSize {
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

	var toRemove []string
	err = st.DB().DoTxn(ctx, nil, func(ctx context.Context) error {
		db := st.DB()
		for _, c := range app.Chats {
			out, err := db.Exec(ctx, `INSERT INTO um_chat (id, name, preview, network, account_id, is_group, last_activity_ms, folded_name)
				VALUES ($1, $2, '', $3, $4, $5, 0, $6) ON CONFLICT (id) DO NOTHING`, c.ID, c.Name, c.Network, c.AccountID, c.IsGroup, store.Fold(c.Name))
			if err != nil {
				return err
			}
			if n, _ := out.RowsAffected(); n > 0 {
				res.Chats++
			}
		}
		touched := map[string]bool{}
		for _, p := range months {
			for _, m := range p.Messages {
				status := ""
				if m.FromMe {
					status = "sent"
				}
				var existedUnsent bool
				existed := true
				if err := db.QueryRow(ctx, "SELECT unsent FROM um_message WHERE id = $1", m.ID).Scan(&existedUnsent); err != nil {
					if !errors.Is(err, sql.ErrNoRows) {
						return err
					}
					existed = false
				}
				body := m.Body
				if m.Unsent {
					body = ""
				}
				out, err := db.Exec(ctx, `INSERT INTO um_message (id, chat_id, sender_id, sender_name, body, status, timestamp_ms, from_me,
						folded, reply_to, reply_gone, edited, unsent)
					VALUES ($1, $2, $3, $4, $5, $6, $7, $8, $9, $10, $11, $12, $13) ON CONFLICT (id) DO NOTHING`,
					m.ID, p.Chat, m.SenderID, m.SenderName, body, status, m.TS, m.FromMe,
					store.Fold(body), m.ReplyTo, m.ReplyGone, m.Edited && !m.Unsent, m.Unsent)
				if err != nil {
					return err
				}
				if n, _ := out.RowsAffected(); n > 0 {
					res.Messages++
					touched[p.Chat] = true
				}
				gone, err := restoreMessageExtras(ctx, st, p.Chat, m, existed, existedUnsent)
				if err != nil {
					return err
				}
				toRemove = append(toRemove, gone...)
				if m.Media != nil && !m.Unsent {
					path := paths[m.Media.Hash]
					out, err = db.Exec(ctx, `INSERT INTO um_media (message_id, kind, name, mime, size, ref, path, used_ms, width, height, duration_ms, folded_name)
						VALUES ($1, $2, $3, $4, $5, NULL, $6, $7, $8, $9, $10, $11) ON CONFLICT (message_id) DO NOTHING`,
						m.ID, m.Media.Kind, m.Media.Name, m.Media.MIME, m.Media.Size, path, m.TS, m.Media.Width, m.Media.Height, m.Media.DurationMS,
						store.Fold(m.Media.Name))
					if err != nil {
						return err
					}
					if n, _ := out.RowsAffected(); n > 0 && path != "" {
						res.Files++
					} else if path != "" {
						// The live message has no file: this one fills it. A file it has stays.
						if _, err = db.Exec(ctx, "UPDATE um_media SET path = $2 WHERE message_id = $1 AND path = ''", m.ID, path); err != nil {
							return err
						}
					}
				}
			}
		}
		for chat := range touched {
			if _, err := db.Exec(ctx, `
				UPDATE um_chat SET
					preview = COALESCE((SELECT body FROM um_message WHERE chat_id = $1 AND NOT unsent ORDER BY timestamp_ms DESC, id DESC LIMIT 1), ''),
					last_activity_ms = MAX(last_activity_ms, COALESCE((SELECT MAX(timestamp_ms) FROM um_message WHERE chat_id = $1), 0))
				WHERE id = $1`, chat); err != nil {
				return err
			}
		}
		if err := restoreOrganising(ctx, st, app); err != nil {
			return err
		}
		return restoreLinks(ctx, st, app.Links)
	})
	if err != nil {
		// Rolled back: the messages are as they were, and so are their files.
		return Restored{Extra: map[string]string{}}, err
	}
	removeFiles(toRemove)
	for k, v := range app.Extra {
		res.Extra[k] = v
	}
	return res, nil
}

// restoreLinks makes a person of each group of chats that has none yet. A chat
// that already belongs to a person keeps it.
func restoreLinks(ctx context.Context, st *store.Store, links []plink) error {
	groups := map[string][]plink{}
	for _, l := range links {
		groups[l.Group] = append(groups[l.Group], l)
	}
	for _, label := range slices.Sorted(mapKeys(groups)) {
		var free []plink
		for _, l := range groups[label] {
			_, found, err := st.Person(ctx, l.Network, l.ChatID)
			if err != nil {
				return err
			}
			if !found {
				free = append(free, l)
			}
		}
		if len(free) == 0 {
			// Everyone is placed already: what the owner chose carries over where the person has no choice yet.
			if person, found, err := st.Person(ctx, groups[label][0].Network, groups[label][0].ChatID); err != nil {
				return err
			} else if found {
				if err = restorePersonProfile(ctx, st, person, groups[label][0]); err != nil {
					return err
				}
			}
			continue
		}
		var person int64
		if err := st.DB().QueryRow(ctx, "INSERT INTO um_person DEFAULT VALUES RETURNING id").Scan(&person); err != nil {
			return err
		}
		for _, l := range free {
			if _, err := st.DB().Exec(ctx, "INSERT INTO um_person_chat (network, chat_id, person_id) VALUES ($1, $2, $3)",
				l.Network, l.ChatID, person); err != nil {
				return err
			}
		}
		if err := restorePersonProfile(ctx, st, person, groups[label][0]); err != nil {
			return err
		}
	}
	return nil
}

const (
	fileOK = iota
	fileMissing
	fileDamaged
)

// restoreFile decrypts the file with this hash into dir and checks the hash.
// state says whether it is there, missing or damaged.
func (r *runner) restoreFile(hash, dir string) (path string, state int, err error) {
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
