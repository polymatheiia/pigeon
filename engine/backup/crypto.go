// Package backup writes the store as a folder of encrypted pieces and reads it
// back. Nothing leaves this package unencrypted, and nothing here logs content.
package backup

import (
	"bytes"
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha256"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"

	"golang.org/x/crypto/argon2"
	"golang.org/x/crypto/chacha20poly1305"
	"golang.org/x/crypto/hkdf"
)

const (
	// HeaderName is the one file whose name says what it is.
	HeaderName = "um-backup.header"

	formatVersion = 1
	chunkSize     = 1 << 20
	keySize       = 32
	noncePrefix   = 16
	checkText     = "unified-messenger-backup-check"
)

var (
	// ErrWrongPassphrase also covers a header that is not ours or was changed.
	ErrWrongPassphrase = errors.New("wrong passphrase")
	// ErrWeakPassphrase refuses a passphrase for a new folder. The folder may be
	// synced to where anyone can guess at it for years.
	ErrWeakPassphrase = errors.New("weak passphrase")
	// ErrDamaged means a piece did not open: it is cut off, changed or not ours.
	ErrDamaged = errors.New("damaged piece")
)

// kdf is the cost of the slow derivation. Tests lower it.
type kdf struct {
	Time, MemoryKiB uint32
	Lanes           uint8
}

// The most a header may ask of the phone before the passphrase is known: twice what Setup uses.
const (
	maxKDFMemoryKiB = 128 * 1024
	minSaltSize     = 8 // a header this code wrote has 16 bytes
	maxKDFTime      = 6
	maxKDFLanes     = 8
)

var defaultKDF = kdf{Time: 3, MemoryKiB: 64 * 1024, Lanes: 4}

// Header is the plain file at the root of the folder.
type Header struct {
	Version   int    `json:"version"`
	Time      uint32 `json:"time"`
	MemoryKiB uint32 `json:"memoryKiB"`
	Lanes     uint8  `json:"lanes"`
	Salt      []byte `json:"salt"`
	FolderID  string `json:"folderID"`
	Check     []byte `json:"check"` // checkText sealed under the content key
}

// Keys is what a passphrase is worth: the master key and what comes of it.
// Master is the value the app keeps protected, so that a run needs no passphrase.
type Keys struct {
	master  []byte
	content []byte
	names   []byte
}

// KeysFromMaster rebuilds the keys from the stored master key.
func KeysFromMaster(master []byte) (*Keys, error) {
	if len(master) != keySize {
		return nil, errors.New("backup key has the wrong length")
	}
	k := &Keys{master: bytes.Clone(master)}
	for _, part := range []struct {
		info string
		out  *[]byte
	}{{"um-backup content", &k.content}, {"um-backup names", &k.names}} {
		*part.out = make([]byte, keySize)
		if _, err := io.ReadFull(hkdf.New(sha256.New, master, nil, []byte(part.info)), *part.out); err != nil {
			return nil, err
		}
	}
	return k, nil
}

// Master returns a copy of the master key.
func (k *Keys) Master() []byte { return bytes.Clone(k.master) }

func derive(passphrase string, salt []byte, p kdf) (*Keys, error) {
	if passphrase == "" {
		return nil, ErrWrongPassphrase
	}
	return KeysFromMaster(argon2.IDKey([]byte(passphrase), salt, p.Time, p.MemoryKiB, p.Lanes, keySize))
}

// NewHeader makes the header and keys of a new backup folder.
func NewHeader(passphrase string) (Header, *Keys, error) {
	return newHeader(passphrase, defaultKDF)
}

func newHeader(passphrase string, p kdf) (Header, *Keys, error) {
	h := Header{Version: formatVersion, Time: p.Time, MemoryKiB: p.MemoryKiB, Lanes: p.Lanes,
		Salt: make([]byte, 16)}
	id := make([]byte, 16)
	if _, err := io.ReadFull(rand.Reader, h.Salt); err != nil {
		return Header{}, nil, err
	}
	if _, err := io.ReadFull(rand.Reader, id); err != nil {
		return Header{}, nil, err
	}
	h.FolderID = hex.EncodeToString(id)
	keys, err := derive(passphrase, h.Salt, p)
	if err != nil {
		return Header{}, nil, err
	}
	var check bytes.Buffer
	if err = keys.seal(&check, bytes.NewReader([]byte(checkText)), HeaderName); err != nil {
		return Header{}, nil, err
	}
	h.Check = check.Bytes()
	return h, keys, nil
}

// Marshal is the bytes of the header file.
func (h Header) Marshal() []byte {
	out, _ := json.Marshal(h) // plain fields cannot fail
	return out
}

// OpenHeader derives the keys with the passphrase and checks them.
func OpenHeader(raw []byte, passphrase string) (Header, *Keys, error) {
	h, err := parseHeader(raw)
	if err != nil {
		return Header{}, nil, err
	}
	keys, err := derive(passphrase, h.Salt, kdf{h.Time, h.MemoryKiB, h.Lanes})
	if err != nil {
		return Header{}, nil, err
	}
	if err = h.verify(keys); err != nil {
		return Header{}, nil, err
	}
	return h, keys, nil
}

// OpenHeaderWithMaster is OpenHeader for the stored master key.
func OpenHeaderWithMaster(raw, master []byte) (Header, *Keys, error) {
	h, err := parseHeader(raw)
	if err != nil {
		return Header{}, nil, err
	}
	keys, err := KeysFromMaster(master)
	if err != nil {
		return Header{}, nil, err
	}
	if err = h.verify(keys); err != nil {
		return Header{}, nil, err
	}
	return h, keys, nil
}

func parseHeader(raw []byte) (Header, error) {
	var h Header
	if err := json.Unmarshal(raw, &h); err != nil || h.Version != formatVersion ||
		len(h.Salt) < minSaltSize || h.Time == 0 || h.Lanes == 0 || h.MemoryKiB > maxKDFMemoryKiB || h.Time > maxKDFTime || h.Lanes > maxKDFLanes {
		return Header{}, ErrWrongPassphrase
	}
	return h, nil
}

func (h Header) verify(keys *Keys) error {
	var out bytes.Buffer
	if err := keys.open(&out, bytes.NewReader(h.Check), HeaderName); err != nil || out.String() != checkText {
		return ErrWrongPassphrase
	}
	return nil
}

// Name is the file name of a logical piece: it says nothing about the piece.
func (k *Keys) Name(logical string) string {
	mac := hmac.New(sha256.New, k.names)
	mac.Write([]byte(logical))
	return hex.EncodeToString(mac.Sum(nil)[:16]) + ".um"
}

func (k *Keys) aead() (cipherAEAD, error) { return chacha20poly1305.NewX(k.content) }

type cipherAEAD interface {
	Seal(dst, nonce, plaintext, additionalData []byte) []byte
	Open(dst, nonce, ciphertext, additionalData []byte) ([]byte, error)
	NonceSize() int
	Overhead() int
}

func chunkNonce(prefix []byte, counter uint64, size int) []byte {
	nonce := make([]byte, size)
	copy(nonce, prefix)
	binary.BigEndian.PutUint64(nonce[size-8:], counter)
	return nonce
}

// chunkAD ties a chunk to the file name and says whether it is the last.
func chunkAD(name string, last bool) []byte {
	ad := append([]byte(name), 0)
	if last {
		return append(ad, 1)
	}
	return append(ad, 0)
}

// seal writes r to w as chunks sealed under name. The stream is never held whole.
func (k *Keys) seal(w io.Writer, r io.Reader, name string) error {
	aead, err := k.aead()
	if err != nil {
		return err
	}
	prefix := make([]byte, noncePrefix)
	if _, err = io.ReadFull(rand.Reader, prefix); err != nil {
		return err
	}
	if _, err = w.Write(prefix); err != nil {
		return err
	}
	buf, next := make([]byte, chunkSize), make([]byte, chunkSize)
	n, err := io.ReadFull(r, buf)
	for counter := uint64(0); ; counter++ {
		if err != nil && err != io.EOF && err != io.ErrUnexpectedEOF {
			return err
		}
		last := err != nil
		var nn int
		if !last {
			nn, err = io.ReadFull(r, next)
			if err == io.EOF {
				last = true // the chunk read was the end of the stream
				err = nil
			} else if err != nil && err != io.ErrUnexpectedEOF {
				return err
			}
		}
		sealed := aead.Seal(nil, chunkNonce(prefix, counter, aead.NonceSize()), buf[:n], chunkAD(name, last))
		if _, werr := w.Write(sealed); werr != nil {
			return werr
		}
		if last {
			return nil
		}
		buf, next = next, buf
		n = nn
	}
}

// open reverses seal. Any change, cut or move gives ErrDamaged; what was
// decrypted before the fault may already have been written to w.
func (k *Keys) open(w io.Writer, r io.Reader, name string) error {
	aead, err := k.aead()
	if err != nil {
		return err
	}
	prefix := make([]byte, noncePrefix)
	if _, err = io.ReadFull(r, prefix); err != nil {
		return ErrDamaged
	}
	size := chunkSize + aead.Overhead()
	buf, next := make([]byte, size), make([]byte, size)
	n, err := io.ReadFull(r, buf)
	for counter := uint64(0); ; counter++ {
		if err != nil && err != io.EOF && err != io.ErrUnexpectedEOF {
			return err
		}
		if err == io.EOF {
			return ErrDamaged // no chunk at all, or the last one was cut off
		}
		last := err != nil
		var nn int
		if !last {
			nn, err = io.ReadFull(r, next)
			if err == io.EOF {
				last = true
				err = nil
			} else if err != nil && err != io.ErrUnexpectedEOF {
				return err
			}
		}
		plain, oerr := aead.Open(nil, chunkNonce(prefix, counter, aead.NonceSize()), buf[:n], chunkAD(name, last))
		if oerr != nil {
			return ErrDamaged
		}
		if _, werr := w.Write(plain); werr != nil {
			return werr
		}
		if last {
			return nil
		}
		buf, next = next, buf
		n = nn
	}
}

func (k *Keys) sealBytes(plain []byte, name string) ([]byte, error) {
	var out bytes.Buffer
	if err := k.seal(&out, bytes.NewReader(plain), name); err != nil {
		return nil, err
	}
	return out.Bytes(), nil
}

func (k *Keys) openBytes(sealed []byte, name string) ([]byte, error) {
	var out bytes.Buffer
	if err := k.open(&out, bytes.NewReader(sealed), name); err != nil {
		return nil, err
	}
	return out.Bytes(), nil
}
