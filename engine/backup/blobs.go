package backup

import (
	"bytes"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"time"
)

// Blobs are the state of something that keeps its own database (a SimpleX profile): its export, the key of that
// database and its files, sealed with the backup key in the same folder. Unlike the message pieces nothing is
// merged: a scope holds one owner's latest set, and another owner's is never written over.

// ErrBlobsOwner means the scope holds the backup of another owner. Nothing was written.
var ErrBlobsOwner = errors.New("the folder holds the backup of another profile")

// ErrBlobsDamaged means the scope's manifest does not open or parse, so whose it is cannot be told.
var ErrBlobsDamaged = fmt.Errorf("%w: a profile's backup manifest", ErrDamaged) // the app matches the start

const (
	blobMagic    = "UMB1\n"
	blobManifest = "blobs"
)

func logicalBlob(hash string) string { return "blob/" + hash }

// Blob is one file, by the plain name it is to have again.
type Blob struct {
	Name string `json:"name"`
	Path string `json:"path"`
}

// BlobSet is what one owner keeps in a scope. Secret is sealed inside the manifest and never staged in the clear.
type BlobSet struct {
	Owner        string
	Title        string
	Disappearing bool
	Secret       []byte
	Tor          string // "on" or "off" for how the owner reached the servers, "" when not said
	Archive      string // path
	Files        []Blob
}

// BlobInfo says whose backup a scope holds.
type BlobInfo struct {
	Owner        string `json:"owner"`
	Title        string `json:"title"`
	Disappearing bool   `json:"disappearing"`
	Tor          string `json:"tor,omitempty"`
	DoneMS       int64  `json:"doneMS"`
}

type blobRef struct {
	Name string `json:"name"`
	Hash string `json:"hash"`
}

type manifest struct {
	BlobInfo
	Secret  []byte    `json:"secret,omitempty"`
	Archive string    `json:"archive,omitempty"` // hash; "" while nothing is complete yet
	Files   []blobRef `json:"files,omitempty"`
	Pending []string  `json:"pending,omitempty"` // files to delete, or that a run has begun to write
}

func plainName(name string) bool {
	// A backslash is an ordinary character in a file name here, and a received file may have one.
	return name != "" && name != "." && name != ".." && !strings.ContainsAny(name, "/\x00")
}

// openBlobs reads the header and returns a runner for the scope.
func openBlobs(f Folder, open func(raw []byte) (*Keys, error), scope, tmp string) (*runner, error) {
	names, err := listNames(f)
	if err != nil {
		return nil, err
	}
	if !names[HeaderName] {
		if len(names) > 0 {
			return nil, ErrNotBackupFolder
		}
		return nil, ErrNoHeader
	}
	raw, err := getBytes(f, HeaderName, tmp)
	if err != nil {
		return nil, err
	}
	keys, err := open(raw)
	if err != nil {
		return nil, err
	}
	return &runner{folder: f, keys: keys, tmp: tmp, scope: scope, names: names}, nil
}

func withStaging(tmpRoot, pattern string, fn func(tmp string) error) error {
	if err := os.MkdirAll(tmpRoot, 0o700); err != nil {
		return err
	}
	tmp, err := os.MkdirTemp(tmpRoot, pattern)
	if err != nil {
		return err
	}
	defer os.RemoveAll(tmp)
	return fn(tmp)
}

func (r *runner) getManifest() (m manifest, found bool, err error) {
	name := r.name(blobManifest)
	if !r.names[name] {
		return m, false, nil
	}
	sealed, err := getBytes(r.folder, name, r.tmp)
	if err != nil {
		return m, false, err
	}
	plain, err := r.keys.openBytes(sealed, name)
	if errors.Is(err, ErrDamaged) {
		return m, false, ErrBlobsDamaged
	}
	if err != nil {
		return m, false, err
	}
	rest, ok := bytes.CutPrefix(plain, []byte(blobMagic))
	if !ok || json.Unmarshal(rest, &m) != nil {
		return manifest{}, false, ErrBlobsDamaged
	}
	return m, true, nil
}

func (r *runner) putManifest(m manifest) error {
	raw, err := json.Marshal(m)
	if err != nil {
		return err
	}
	return r.putSealed(blobManifest, append([]byte(blobMagic), raw...))
}

// live are the files a manifest refers to.
func (r *runner) live(m manifest) []string {
	var names []string
	if m.Archive != "" {
		names = append(names, r.name(logicalBlob(m.Archive)))
	}
	for _, f := range m.Files {
		names = append(names, r.name(logicalBlob(f.Hash)))
	}
	return names
}

func hashFile(path string) (string, error) {
	f, err := os.Open(path)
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

// errChanged means a file was written to while it was being sealed.
var errChanged = errors.New("file changed while it was read")

func (r *runner) putBlob(hash, path string) error {
	name := r.name(logicalBlob(hash))
	src, err := os.Open(path)
	if err != nil {
		return err
	}
	defer src.Close()
	out, err := os.CreateTemp(r.tmp, "blob-*")
	if err != nil {
		return err
	}
	defer os.Remove(out.Name())
	h := sha256.New()
	err = r.keys.seal(out, io.TeeReader(src, h), name)
	if cerr := out.Close(); err == nil {
		err = cerr
	}
	if err != nil {
		return err
	}
	if hex.EncodeToString(h.Sum(nil)) != hash {
		return errChanged
	}
	return r.folder.Put(name, out.Name())
}

// PutBlobs makes set what the scope holds. The manifest is written last, so a run that is cut short leaves the set
// before it whole; what such a run had begun to write is noted first and taken out by the next one.
func PutBlobs(ctx context.Context, f Folder, master []byte, scope, tmpRoot string, set BlobSet) (res Result, err error) {
	if set.Owner == "" || scope == "" || set.Archive == "" {
		return res, errors.New("a blob set needs an owner, a scope and an archive")
	}
	for _, b := range set.Files {
		if !plainName(b.Name) {
			return res, errors.New("bad blob name")
		}
	}
	err = withStaging(tmpRoot, "blobs-", func(tmp string) error {
		r, err := openBlobs(f, func(raw []byte) (*Keys, error) {
			_, keys, err := OpenHeaderWithMaster(raw, master)
			return keys, err
		}, scope, tmp)
		if err != nil {
			return err
		}
		old, found, err := r.getManifest()
		if err != nil {
			return err
		}
		if found && old.Owner != set.Owner {
			return ErrBlobsOwner
		}
		next := manifest{BlobInfo: BlobInfo{Owner: set.Owner, Title: set.Title, Disappearing: set.Disappearing, Tor: set.Tor}, Secret: set.Secret}
		if next.Archive, err = hashFile(set.Archive); err != nil {
			return err
		}
		paths := map[string]string{next.Archive: set.Archive}
		for _, b := range set.Files {
			hash, err := hashFile(b.Path)
			if os.IsNotExist(err) {
				continue
			}
			if err != nil {
				return err
			}
			paths[hash] = b.Path
			next.Files = append(next.Files, blobRef{Name: b.Name, Hash: hash})
		}
		var fresh []string
		for hash := range paths {
			if name := r.name(logicalBlob(hash)); !r.names[name] {
				fresh = append(fresh, name)
			}
		}
		if err = ctx.Err(); err != nil {
			return err
		}
		if len(fresh) > 0 {
			intent := old
			intent.Owner = set.Owner
			intent.Pending = slices.Compact(slices.Sorted(slices.Values(append(slices.Clone(old.Pending), fresh...))))
			if err = r.putManifest(intent); err != nil {
				return err
			}
		}
		for _, hash := range slices.Sorted(mapKeys(paths)) {
			if err = ctx.Err(); err != nil {
				return err
			}
			if r.names[r.name(logicalBlob(hash))] {
				continue
			}
			err = r.putBlob(hash, paths[hash])
			if errors.Is(err, errChanged) && hash != next.Archive {
				next.Files = slices.DeleteFunc(next.Files, func(b blobRef) bool { return b.Hash == hash })
				continue
			}
			if err != nil {
				return err
			}
			res.Written++
		}
		live := r.live(next)
		drop := append(append(r.live(old), old.Pending...), fresh...)
		drop = slices.DeleteFunc(drop, func(n string) bool { return slices.Contains(live, n) })
		next.Pending = slices.Compact(slices.Sorted(slices.Values(drop)))
		next.DoneMS = time.Now().UnixMilli()
		if err = r.putManifest(next); err != nil {
			return err
		}
		if len(next.Pending) > 0 {
			var failed []string
			for _, name := range next.Pending {
				if r.folder.Delete(name) != nil {
					failed = append(failed, name)
					continue
				}
				res.Deleted++
			}
			next.Pending = failed
			if err = r.putManifest(next); err != nil {
				return err
			}
		}
		res.DoneMS = next.DoneMS
		return nil
	})
	return res, err
}

func withPassphrase(passphrase string) func(raw []byte) (*Keys, error) {
	return func(raw []byte) (*Keys, error) {
		_, keys, err := OpenHeader(raw, passphrase)
		return keys, err
	}
}

// BlobsInfo says whether the scope holds a complete set, and whose.
func BlobsInfo(f Folder, passphrase, scope, tmpRoot string) (BlobInfo, bool, error) {
	return blobsInfo(f, withPassphrase(passphrase), scope, tmpRoot)
}

// BlobsInfoWithKey is BlobsInfo for a run, which holds the key.
func BlobsInfoWithKey(f Folder, master []byte, scope, tmpRoot string) (BlobInfo, bool, error) {
	return blobsInfo(f, func(raw []byte) (*Keys, error) {
		_, keys, err := OpenHeaderWithMaster(raw, master)
		return keys, err
	}, scope, tmpRoot)
}

func blobsInfo(f Folder, open func(raw []byte) (*Keys, error), scope, tmpRoot string) (info BlobInfo, found bool, err error) {
	err = withStaging(tmpRoot, "info-", func(tmp string) error {
		r, err := openBlobs(f, open, scope, tmp)
		if err != nil {
			return err
		}
		m, ok, err := r.getManifest()
		if ok && m.Archive != "" {
			info, found = m.BlobInfo, true
		}
		return err
	})
	return info, found, err
}

// PickScope returns the scope that owner's set is to go to: preferred while it has no manifest or holds owner's set.
// Where preferred holds another's set, or a manifest that does not open, it is the first of all that holds owner's,
// else the first without a manifest, else preferred, which [PutBlobs] then refuses. Nothing is written.
func PickScope(f Folder, master []byte, owner, preferred string, all []string, tmpRoot string) (scope string, err error) {
	scope = preferred
	err = withStaging(tmpRoot, "pick-", func(tmp string) error {
		r, err := openBlobs(f, func(raw []byte) (*Keys, error) {
			_, keys, err := OpenHeaderWithMaster(raw, master)
			return keys, err
		}, preferred, tmp)
		if err != nil {
			return err
		}
		m, found, err := r.getManifest()
		if err != nil && !errors.Is(err, ErrBlobsDamaged) {
			return err
		}
		if err == nil && (!found || m.Owner == owner) {
			return nil
		}
		free := ""
		for _, other := range all {
			r.scope = other
			m, found, err := r.getManifest()
			switch {
			case errors.Is(err, ErrBlobsDamaged):
			case err != nil:
				return err
			case !found:
				if free == "" {
					free = other
				}
			case m.Owner == owner:
				scope = other
				return nil
			}
		}
		if free != "" {
			scope = free
		}
		return nil
	})
	return scope, err
}

// getBlob writes the plain content of a blob to dst, which must not be there yet. Nothing is left at dst unless
// all of it opened and it is what the manifest says.
func (r *runner) getBlob(hash, dst string) (err error) {
	// The hash names a file: only a SHA-256 in hex is used as one.
	if len(hash) != 64 || strings.Trim(hash, "0123456789abcdef") != "" {
		return ErrDamaged
	}
	name := r.name(logicalBlob(hash))
	if !r.names[name] {
		return os.ErrNotExist
	}
	piece := filepath.Join(r.tmp, "piece")
	defer os.Remove(piece)
	if err = r.folder.Get(name, piece); err != nil {
		return err
	}
	in, err := os.Open(piece)
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
	if err != nil {
		return err
	}
	defer func() {
		if cerr := out.Close(); err == nil {
			err = cerr
		}
		if err != nil {
			os.Remove(dst)
		}
	}()
	h := sha256.New()
	if err = r.keys.open(io.MultiWriter(out, h), in, name); err != nil {
		return err
	}
	if hex.EncodeToString(h.Sum(nil)) != hash {
		return ErrDamaged
	}
	return nil
}

// GetBlobs writes the scope's set into destDir, which it makes: the archive as destDir/archive.zip and the files
// under destDir/files. A file that is gone or damaged is counted in missing; without the archive nothing is left.
func GetBlobs(ctx context.Context, f Folder, passphrase, scope, destDir, tmpRoot string) (set BlobSet, missing int, err error) {
	err = withStaging(tmpRoot, "get-", func(tmp string) (err error) {
		r, err := openBlobs(f, withPassphrase(passphrase), scope, tmp)
		if err != nil {
			return err
		}
		m, found, err := r.getManifest()
		if err != nil {
			return err
		}
		if !found || m.Archive == "" {
			return ErrNoHeader
		}
		files := filepath.Join(destDir, "files")
		archive := filepath.Join(destDir, "archive.zip")
		if err = os.MkdirAll(files, 0o700); err != nil {
			return err
		}
		defer func() {
			if err != nil {
				os.RemoveAll(files)
				os.Remove(archive)
			}
		}()
		if err = r.getBlob(m.Archive, archive); err != nil {
			return err
		}
		set = BlobSet{Owner: m.Owner, Title: m.Title, Disappearing: m.Disappearing, Tor: m.Tor, Secret: m.Secret, Archive: archive}
		for _, b := range m.Files {
			if err = ctx.Err(); err != nil {
				return err
			}
			if !plainName(b.Name) {
				missing++
				continue
			}
			dst := filepath.Join(files, b.Name)
			if gerr := r.getBlob(b.Hash, dst); gerr != nil {
				if !errors.Is(gerr, ErrDamaged) && !errors.Is(gerr, os.ErrNotExist) {
					return gerr
				}
				missing++
				continue
			}
			set.Files = append(set.Files, Blob{Name: b.Name, Path: dst})
		}
		return nil
	})
	if err != nil {
		return BlobSet{}, 0, err
	}
	return set, missing, nil
}
