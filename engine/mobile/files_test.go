package mobile

import (
	"bytes"
	"crypto/rand"
	"os"
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"
)

func newFiles(t *testing.T, key []byte) *Files {
	t.Helper()
	f, err := NewFiles(key)
	require.NoError(t, err)
	return f
}

func fileKey() []byte {
	key := make([]byte, 32)
	_, _ = rand.Read(key)
	return key
}

func sealFor(t *testing.T, f *Files, path string, data []byte) {
	t.Helper()
	w, err := f.Create(path)
	require.NoError(t, err)
	defer w.Close()
	require.NoError(t, w.Write(data))
	require.NoError(t, w.Commit())
}

func TestFilesWriteAndReadAtAnyPlace(t *testing.T) {
	f := newFiles(t, fileKey())
	path := filepath.Join(t.TempDir(), "a"+SealedSuffix)
	data := make([]byte, 200_000)
	_, _ = rand.Read(data)
	sealFor(t, f, path, data)

	raw, err := os.ReadFile(path)
	require.NoError(t, err)
	require.False(t, bytes.Contains(raw, data[:64]))

	in, err := f.Open(path)
	require.NoError(t, err)
	defer in.Close()
	require.EqualValues(t, len(data), in.Size())
	got, err := in.ReadAt(65_000, 2_000)
	require.NoError(t, err)
	require.Equal(t, data[65_000:67_000], got)

	// The end is a short read and then an empty one, not an error.
	got, err = in.ReadAt(199_990, 100)
	require.NoError(t, err)
	require.Equal(t, data[199_990:], got)
	got, err = in.ReadAt(200_000, 100)
	require.NoError(t, err)
	require.Empty(t, got)

	for _, wrong := range [][2]int64{{-1, 10}, {0, -1}} {
		_, err = in.ReadAt(wrong[0], wrong[1])
		require.Error(t, err)
	}
	// A size out of a broken file must not ask for that much memory.
	got, err = in.ReadAt(0, 1<<62)
	require.NoError(t, err)
	require.Equal(t, data, got)
}

func TestFilesReadAPlainFileToo(t *testing.T) {
	path := filepath.Join(t.TempDir(), "a.jpg")
	require.NoError(t, os.WriteFile(path, []byte("plain"), 0o600))
	in, err := newFiles(t, fileKey()).Open(path)
	require.NoError(t, err)
	defer in.Close()
	got, err := in.ReadAt(0, 100)
	require.NoError(t, err)
	require.Equal(t, "plain", string(got))
}

func TestFilesNeedTheirKey(t *testing.T) {
	_, err := NewFiles([]byte("short"))
	require.Error(t, err)
	path := filepath.Join(t.TempDir(), "a"+SealedSuffix)
	sealFor(t, newFiles(t, fileKey()), path, []byte("content"))
	_, err = newFiles(t, fileKey()).Open(path)
	require.Error(t, err)
}

func TestAFileThatWasNotCommittedLeavesNothing(t *testing.T) {
	dir := t.TempDir()
	w, err := newFiles(t, fileKey()).Create(filepath.Join(dir, "a"+SealedSuffix))
	require.NoError(t, err)
	require.NoError(t, w.Write([]byte("content")))
	w.Close()
	entries, err := os.ReadDir(dir)
	require.NoError(t, err)
	require.Empty(t, entries)
	require.Error(t, w.Commit())
}

// The app opens what the engine sealed with the key it gave the engine.
func TestTheAppsKeySealsTheEnginesFiles(t *testing.T) {
	key := fileKey()
	for name, open := range map[string]func(dir string) (*Session, error){
		"messenger": func(dir string) (*Session, error) { return Open(dir, make([]byte, 32), key, nil) },
		"whatsapp":  func(dir string) (*Session, error) { return OpenWhatsApp(dir, make([]byte, 32), key, WhatsApp1, nil) },
		"instagram": func(dir string) (*Session, error) { return OpenInstagram(dir, make([]byte, 32), key, Instagram, nil) },
	} {
		t.Run(name, func(t *testing.T) {
			dir := t.TempDir()
			s, err := open(dir)
			require.NoError(t, err)
			defer s.Close()
			path := filepath.Join(dir, "x"+SealedSuffix)
			require.NoError(t, s.engine.Files().WriteFile(path, []byte("content")))
			in, err := newFiles(t, key).Open(path)
			require.NoError(t, err)
			defer in.Close()
			got, err := in.ReadAt(0, 100)
			require.NoError(t, err)
			require.Equal(t, "content", string(got))
		})
	}
	_, err := Open(t.TempDir(), make([]byte, 32), []byte("short"), nil)
	require.Error(t, err)
}
