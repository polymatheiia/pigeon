package sealed

import (
	"bytes"
	"crypto/rand"
	"errors"
	"io"
	"os"
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"
)

func newBox(t *testing.T) *Box {
	t.Helper()
	key := make([]byte, KeySize)
	_, _ = rand.Read(key)
	b, err := New(key)
	require.NoError(t, err)
	return b
}

func content(size int) []byte {
	data := make([]byte, size)
	_, _ = rand.Read(data)
	return data
}

func write(t *testing.T, b *Box, path string, data []byte) {
	t.Helper()
	require.NoError(t, b.WriteFile(path, data))
}

func TestWhatIsWrittenIsReadBack(t *testing.T) {
	b := newBox(t)
	for _, size := range []int{0, 1, chunkSize - 1, chunkSize, chunkSize + 1, 2 * chunkSize, 3*chunkSize + 7} {
		path := filepath.Join(t.TempDir(), "a"+Suffix)
		data := content(size)
		write(t, b, path, data)

		got, err := b.ReadFile(path)
		require.NoError(t, err, size)
		require.True(t, bytes.Equal(data, got), size)
		plain, err := Size(path)
		require.NoError(t, err)
		require.EqualValues(t, size, plain)
		info, err := os.Stat(path)
		require.NoError(t, err)
		require.EqualValues(t, 0o600, info.Mode().Perm())
	}
}

func TestTheFileHoldsNoContent(t *testing.T) {
	path := filepath.Join(t.TempDir(), "a"+Suffix)
	write(t, newBox(t), path, bytes.Repeat([]byte("SECRET-CONTENT "), 10000))
	raw, err := os.ReadFile(path)
	require.NoError(t, err)
	require.NotContains(t, string(raw), "SECRET")
}

func TestReadsAtAnyOffset(t *testing.T) {
	b := newBox(t)
	path := filepath.Join(t.TempDir(), "a"+Suffix)
	data := content(3*chunkSize + 100)
	write(t, b, path, data)
	r, err := b.Open(path)
	require.NoError(t, err)
	defer r.Close()
	require.EqualValues(t, len(data), r.Size())
	for _, at := range []int{3*chunkSize + 50, 0, chunkSize - 3, 2*chunkSize - 1, chunkSize} {
		got := make([]byte, 50)
		n, err := r.ReadAt(got, int64(at))
		require.NoError(t, err)
		require.Equal(t, 50, n)
		require.True(t, bytes.Equal(data[at:at+50], got), at)
	}
	got := make([]byte, 50)
	n, err := r.ReadAt(got, int64(len(data)-10))
	require.ErrorIs(t, err, io.EOF)
	require.Equal(t, 10, n)
	_, err = r.Seek(-5, io.SeekEnd)
	require.NoError(t, err)
	rest, err := io.ReadAll(r)
	require.NoError(t, err)
	require.Equal(t, data[len(data)-5:], rest)
}

func TestAnyChangeIsRefused(t *testing.T) {
	b := newBox(t)
	dir := t.TempDir()
	path := filepath.Join(dir, "a"+Suffix)
	write(t, b, path, content(2*chunkSize+10))
	raw, err := os.ReadFile(path)
	require.NoError(t, err)
	whole := chunkSize + overhead
	swapped := bytes.Clone(raw)
	copy(swapped[prefixSize:], raw[prefixSize+whole:prefixSize+2*whole])
	copy(swapped[prefixSize+whole:], raw[prefixSize:prefixSize+whole])
	flipped := bytes.Clone(raw)
	flipped[prefixSize+whole+5] ^= 1
	for name, changed := range map[string][]byte{
		"cut at a chunk":     raw[:prefixSize+2*whole],
		"cut inside a chunk": raw[:len(raw)-1],
		"only the start":     raw[:prefixSize],
		"nothing":            nil,
		"chunks swapped":     swapped,
		"one bit":            flipped,
		"longer":             append(bytes.Clone(raw), 0),
	} {
		require.NoError(t, os.WriteFile(path, changed, 0o600))
		_, err := b.ReadFile(path)
		require.ErrorIs(t, err, ErrDamaged, name)
	}
	// Under another name it is another file.
	other := filepath.Join(dir, "b"+Suffix)
	require.NoError(t, os.WriteFile(other, raw, 0o600))
	_, err = b.ReadFile(other)
	require.ErrorIs(t, err, ErrDamaged)
	// With another key too.
	require.NoError(t, os.WriteFile(path, raw, 0o600))
	_, err = newBox(t).ReadFile(path)
	require.ErrorIs(t, err, ErrDamaged)
}

// Opening finds a cut file at once: a player would otherwise show the start of it as the whole.
func TestOpeningACutFileFails(t *testing.T) {
	b := newBox(t)
	path := filepath.Join(t.TempDir(), "a"+Suffix)
	write(t, b, path, content(3*chunkSize))
	require.NoError(t, os.Truncate(path, prefixSize+2*(chunkSize+overhead)))
	_, err := b.Open(path)
	require.ErrorIs(t, err, ErrDamaged)
}

// The name says whether a file is sealed, never its content: a sender chooses the content.
func TestAPlainFileIsReadAsItIs(t *testing.T) {
	path := filepath.Join(t.TempDir(), "plain")
	require.NoError(t, os.WriteFile(path, []byte("content"), 0o600))
	for _, b := range []*Box{newBox(t), nil} {
		got, err := b.ReadFile(path)
		require.NoError(t, err)
		require.Equal(t, "content", string(got))
	}
	size, err := Size(path)
	require.NoError(t, err)
	require.EqualValues(t, 7, size)
}

func TestWithoutAKeyNothingSealedIsReadOrWritten(t *testing.T) {
	path := filepath.Join(t.TempDir(), "a"+Suffix)
	var none *Box
	require.Error(t, none.WriteFile(path, []byte("x")))
	_, err := os.Stat(path)
	require.ErrorIs(t, err, os.ErrNotExist)
	write(t, newBox(t), path, []byte("x"))
	_, err = none.ReadFile(path)
	require.Error(t, err)
}

// An unfinished file is never under its final name, and goes when it is given up.
func TestAnUnfinishedFileLeavesNothing(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "a"+Suffix)
	w, err := newBox(t).Create(path)
	require.NoError(t, err)
	_, err = w.Write(content(2 * chunkSize))
	require.NoError(t, err)
	_, err = os.Stat(path)
	require.ErrorIs(t, err, os.ErrNotExist)
	w.Close()
	entries, err := os.ReadDir(dir)
	require.NoError(t, err)
	require.Empty(t, entries)
}

func TestAPlainFileIsSealedInPlace(t *testing.T) {
	b := newBox(t)
	plain := filepath.Join(t.TempDir(), "photo")
	data := content(chunkSize + 5)
	require.NoError(t, os.WriteFile(plain, data, 0o600))
	path, err := b.Seal(plain)
	require.NoError(t, err)
	require.Equal(t, plain+Suffix, path)
	got, err := b.ReadFile(path)
	require.NoError(t, err)
	require.True(t, bytes.Equal(data, got))
	// The caller removes it once the new path is recorded.
	_, err = os.Stat(plain)
	require.NoError(t, err)
}

func TestScratchHasNoName(t *testing.T) {
	dir := t.TempDir()
	for _, size := range []int64{0, 10, maxInMemory + 1} {
		f, err := Scratch(dir, size)
		require.NoError(t, err)
		_, err = f.WriteString("content")
		require.NoError(t, err)
		got := make([]byte, 7)
		_, err = f.ReadAt(got, 0)
		require.NoError(t, err)
		require.Equal(t, "content", string(got))
		entries, err := os.ReadDir(dir)
		require.NoError(t, err)
		require.Empty(t, entries)
		require.NoError(t, f.Close())
	}
}

func TestTheKeyIsNotTheDatabaseKey(t *testing.T) {
	db := content(KeySize)
	key, err := KeyFrom(db)
	require.NoError(t, err)
	require.Len(t, key, KeySize)
	require.NotEqual(t, db, key)
	again, err := KeyFrom(db)
	require.NoError(t, err)
	require.Equal(t, key, again)
	_, err = New(db[:5])
	require.Error(t, err)
}

// The new name is on disk only once the directory is: whoever removes the plain
// file after a Commit must not be able to lose both.
func TestCommitSyncsTheDirectoryAfterTheRename(t *testing.T) {
	defer func(sync func(string) error) { syncDir = sync }(syncDir)
	dir := t.TempDir()
	plain := filepath.Join(dir, "a")
	require.NoError(t, os.WriteFile(plain, []byte("x"), 0o600))
	box, err := New(make([]byte, KeySize))
	require.NoError(t, err)
	var synced []string
	syncDir = func(d string) error {
		require.Equal(t, dir, d)
		names, err := filepath.Glob(filepath.Join(d, "*"))
		require.NoError(t, err)
		synced = names
		return errors.New("disk full")
	}

	_, err = box.Seal(plain)
	require.ErrorContains(t, err, "disk full")
	require.Equal(t, []string{plain, plain + Suffix}, synced, "renamed, and nothing temporary left")
	require.FileExists(t, plain)
}
