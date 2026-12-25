// Package sealed keeps files encrypted on the phone: attachments, pictures of
// people, what is being sent. A sealed file is read at any offset without
// decrypting the rest, so a video plays and seeks with no plain copy on disk.
//
// A file is 16 random bytes and then chunks of 64 KiB, each sealed with
// XChaCha20-Poly1305. A chunk is bound to the name of its file, to its place and
// to being the last one or not: a cut, moved, renamed or changed file does not open.
package sealed

import (
	"crypto/cipher"
	"crypto/hkdf"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"errors"
	"io"
	"os"
	"path/filepath"
	"strings"
	"sync"

	"golang.org/x/crypto/chacha20poly1305"
	"golang.org/x/sys/unix"
)

const (
	// Suffix ends the name of every sealed file. The name alone says that a file
	// is sealed: whoever sent the content chose the content.
	Suffix = ".sealed"
	// KeySize is the length of the key.
	KeySize = 32
	// TempSuffix ends the name of a file that is still being written.
	TempSuffix = ".tmp"

	chunkSize  = 64 << 10
	prefixSize = 16
	overhead   = chacha20poly1305.Overhead
	// maxInMemory is the largest scratch file that is held in memory only.
	maxInMemory = 32 << 20
)

var (
	// ErrDamaged means a file did not open: it is cut off, changed, or sealed with another key.
	ErrDamaged = errors.New("the file is damaged")
	errNoKey   = errors.New("no key for sealed files")
)

// Box seals and opens files with one key. A nil Box reads plain files only.
type Box struct{ aead cipher.AEAD }

// New returns the box of a key. The key's bytes belong to the caller again.
func New(key []byte) (*Box, error) {
	if len(key) != KeySize {
		return nil, errors.New("the key for files has the wrong length")
	}
	aead, err := chacha20poly1305.NewX(key)
	if err != nil {
		return nil, err
	}
	return &Box{aead}, nil
}

// KeyFrom derives the key for files from a database key.
func KeyFrom(databaseKey []byte) ([]byte, error) {
	return hkdf.Key(sha256.New, databaseKey, nil, "pigeon files", KeySize)
}

// Is says whether the file of this name is sealed.
func Is(path string) bool { return strings.HasSuffix(path, Suffix) }

func nonce(prefix []byte, chunk int64) []byte {
	out := make([]byte, chacha20poly1305.NonceSizeX)
	copy(out, prefix)
	binary.BigEndian.PutUint64(out[prefixSize:], uint64(chunk))
	return out
}

func bound(name string, last bool) []byte {
	if last {
		return append([]byte(name), 0, 1)
	}
	return append([]byte(name), 0, 0)
}

// plainSize is how much content a sealed file of this size holds, and in how many chunks.
func plainSize(size int64) (plain, chunks int64, err error) {
	body := size - prefixSize
	chunks = (body + chunkSize + overhead - 1) / (chunkSize + overhead)
	plain = body - chunks*overhead
	// Only a file with no content has a chunk with none.
	if body < overhead || plain < 0 || chunks > 1 && plain <= (chunks-1)*chunkSize {
		return 0, 0, ErrDamaged
	}
	return plain, chunks, nil
}

// Size is the size of a file's content, sealed or plain. It reads none of it.
func Size(path string) (int64, error) {
	info, err := os.Stat(path)
	if err != nil || !Is(path) {
		if err != nil {
			return 0, err
		}
		return info.Size(), nil
	}
	size, _, err := plainSize(info.Size())
	return size, err
}

// Writer writes one sealed file. Commit puts it under its name; Close without
// that leaves nothing.
type Writer struct {
	box    *Box
	path   string
	file   *os.File
	prefix [prefixSize]byte
	buf    []byte
	chunk  int64
	size   int64
	err    error
}

// Create starts a sealed file that will be at path, whose directory exists.
func (b *Box) Create(path string) (*Writer, error) {
	if b == nil {
		return nil, errNoKey
	} else if !Is(path) {
		return nil, errors.New("not the name of a sealed file")
	}
	w := &Writer{box: b, path: path, buf: make([]byte, 0, chunkSize+overhead)}
	if _, err := rand.Read(w.prefix[:]); err != nil {
		return nil, err
	}
	file, err := os.CreateTemp(filepath.Dir(path), "*"+TempSuffix) // mode 0600
	if err != nil {
		return nil, err
	}
	w.file = file
	if _, err = file.Write(w.prefix[:]); err != nil {
		w.Close()
		return nil, err
	}
	return w, nil
}

// flush seals what is held as one chunk.
func (w *Writer) flush(last bool) error {
	sealed := w.box.aead.Seal(w.buf[:0], nonce(w.prefix[:], w.chunk), w.buf, bound(filepath.Base(w.path), last))
	_, err := w.file.Write(sealed)
	w.buf = w.buf[:0]
	w.chunk++
	return err
}

func (w *Writer) Write(p []byte) (n int, err error) {
	for len(p) > 0 && w.err == nil {
		// A full chunk waits for the next byte: only then is it known not to be the last.
		if len(w.buf) == chunkSize {
			if w.err = w.flush(false); w.err != nil {
				break
			}
		}
		take := min(len(p), chunkSize-len(w.buf))
		w.buf = append(w.buf, p[:take]...)
		p, n = p[take:], n+take
		w.size += int64(take)
	}
	return n, w.err
}

// Size is how much content was written.
func (w *Writer) Size() int64 { return w.size }

// syncDir puts a directory's names on disk. Tests replace it.
var syncDir = func(dir string) error {
	handle, err := os.Open(dir)
	if err != nil {
		return err
	}
	return errors.Join(handle.Sync(), handle.Close())
}

// Commit ends the file and puts it under its name.
func (w *Writer) Commit() error {
	defer w.Close()
	if w.err != nil {
		return w.err
	}
	if err := w.flush(true); err != nil {
		return err
	}
	if err := w.file.Sync(); err != nil {
		return err
	}
	if err := os.Rename(w.file.Name(), w.path); err != nil {
		return err
	}
	// Without it a power cut can undo the rename, after the caller has removed
	// what the file was made from.
	return syncDir(filepath.Dir(w.path))
}

// Close removes what was not committed.
func (w *Writer) Close() error {
	if w.file == nil {
		return nil
	}
	w.err = os.ErrClosed
	name := w.file.Name()
	err := w.file.Close()
	w.file = nil
	// After Commit there is nothing left under the temporary name.
	_ = os.Remove(name)
	return err
}

// WriteFile seals data as the file at path.
func (b *Box) WriteFile(path string, data []byte) error {
	w, err := b.Create(path)
	if err != nil {
		return err
	}
	defer w.Close()
	if _, err = w.Write(data); err != nil {
		return err
	}
	return w.Commit()
}

// Seal writes the sealed copy of a plain file beside it and returns its path.
// The plain one stays: the caller removes it once the new path is recorded.
func (b *Box) Seal(plain string) (string, error) {
	in, err := os.Open(plain)
	if err != nil {
		return "", err
	}
	defer in.Close()
	w, err := b.Create(plain + Suffix)
	if err != nil {
		return "", err
	}
	defer w.Close()
	if _, err = io.Copy(w, in); err != nil {
		return "", err
	}
	return plain + Suffix, w.Commit()
}

// Reader reads the content of a file, sealed or plain. ReadAt may be called from
// several goroutines; Read and Seek may not.
type Reader struct {
	*io.SectionReader
	file *os.File
}

func (r *Reader) Close() error { return r.file.Close() }

// chunks is the content of a sealed file, by offset.
type chunks struct {
	box    *Box
	file   *os.File
	name   string
	prefix [prefixSize]byte
	size   int64
	count  int64

	mu   sync.Mutex
	held int64 // guarded by mu: the chunk in open, -1 for none
	open []byte
	raw  []byte
}

func (c *chunks) load(chunk int64) error {
	if c.held == chunk {
		return nil
	}
	last := chunk == c.count-1
	size := int64(chunkSize)
	if last {
		size = c.size - chunk*chunkSize
	}
	c.held = -1
	raw := c.raw[:size+overhead]
	if _, err := c.file.ReadAt(raw, prefixSize+chunk*(chunkSize+overhead)); err == io.EOF {
		return ErrDamaged // cut since it was opened
	} else if err != nil {
		return err
	}
	open, err := c.box.aead.Open(c.open[:0], nonce(c.prefix[:], chunk), raw, bound(c.name, last))
	if err != nil {
		return ErrDamaged
	}
	c.open, c.held = open, chunk
	return nil
}

func (c *chunks) ReadAt(p []byte, at int64) (n int, err error) {
	if at < 0 {
		return 0, os.ErrInvalid
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	for n < len(p) {
		if at >= c.size {
			return n, io.EOF
		}
		if err = c.load(at / chunkSize); err != nil {
			return n, err
		}
		read := copy(p[n:], c.open[at%chunkSize:])
		n, at = n+read, at+int64(read)
	}
	return n, nil
}

// Open opens a file's content for reading. A sealed file that was cut off fails here.
func (b *Box) Open(path string) (*Reader, error) {
	if b == nil && Is(path) {
		return nil, errNoKey
	}
	file, err := os.Open(path)
	if err != nil {
		return nil, err
	}
	size, content, err := b.content(file, path)
	if err != nil {
		file.Close()
		return nil, err
	}
	return &Reader{io.NewSectionReader(content, 0, size), file}, nil
}

func (b *Box) content(file *os.File, path string) (int64, io.ReaderAt, error) {
	info, err := file.Stat()
	if err != nil {
		return 0, nil, err
	} else if !Is(path) {
		return info.Size(), file, nil
	}
	c := &chunks{box: b, file: file, name: filepath.Base(path), held: -1,
		open: make([]byte, 0, chunkSize), raw: make([]byte, chunkSize+overhead)}
	if c.size, c.count, err = plainSize(info.Size()); err != nil {
		return 0, nil, err
	}
	if _, err = file.ReadAt(c.prefix[:], 0); err != nil {
		return 0, nil, err
	}
	// The last chunk says that it is the last.
	return c.size, c, c.load(c.count - 1)
}

// ReadFile returns the whole content of a file, sealed or plain.
func (b *Box) ReadFile(path string) ([]byte, error) {
	r, err := b.Open(path)
	if err != nil {
		return nil, err
	}
	defer r.Close()
	data := make([]byte, r.Size())
	_, err = io.ReadFull(r, data)
	return data, err
}

// Scratch returns an empty file with no name, for code that can only work on a
// real file. Up to 32 MiB it is in memory. A larger one, or one whose size is not
// known (0), is in dir, where nothing can find it and closing it frees it: its
// blocks are not overwritten.
func Scratch(dir string, size int64) (*os.File, error) {
	if size > 0 && size <= maxInMemory {
		if fd, err := unix.MemfdCreate("scratch", unix.MFD_CLOEXEC); err == nil {
			return os.NewFile(uintptr(fd), "scratch"), nil
		}
	}
	file, err := os.CreateTemp(dir, "*"+TempSuffix)
	if err != nil {
		return nil, err
	}
	if err = os.Remove(file.Name()); err != nil {
		file.Close()
		return nil, err
	}
	return file, nil
}
