package core

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"pigeon/engine/fakenet"
	"pigeon/engine/sealed"
	"pigeon/engine/store"
)

// plainAgain puts a kept file back as earlier versions kept it, and returns its old path.
func plainAgain(t *testing.T, e *Engine, path string) string {
	t.Helper()
	plain := path[:len(path)-len(sealed.Suffix)]
	require.NoError(t, os.WriteFile(plain, []byte(contentOf(t, e, path)), 0o600))
	require.NoError(t, os.Remove(path))
	for _, table := range []string{"um_media", "um_picture"} {
		_, err := e.db.Exec(ctx, "UPDATE "+table+" SET path = $2 WHERE path = $1", path, plain)
		require.NoError(t, err)
	}
	return plain
}

// Files kept in the open by an earlier version are sealed when the engine opens.
func TestOpenSealsWhatWasKeptInTheOpen(t *testing.T) {
	e, net, dir := loggedIn(t)
	net.SetAvatar("anna-id", []byte("face"))
	net.Deliver("anna", "m1", "anna-id", "hi")
	chatID := onlyChat(t, e).ID
	sent, err := e.SendFile(ctx, chatID, source(t, "sent"), "photo", "image/jpeg", "a.jpg", store.MediaInfo{})
	require.NoError(t, err)
	failed := failedFile(t, e, net, chatID, "failed")
	face := filepath.Join(dir, "media", "pictures", "face")
	require.NoError(t, os.MkdirAll(filepath.Dir(face), 0o700))
	require.NoError(t, os.WriteFile(face, []byte("face"), 0o600))
	require.NoError(t, e.st.SetPicture(ctx, chatID, face, 4, e.now().UnixMilli()))
	// A picture an interrupted write left, which nothing else removes.
	require.NoError(t, os.WriteFile(face+"2.tmp", []byte("face"), 0o600))
	plain := []string{plainAgain(t, e, cachePath(dir, sent)), plainAgain(t, e, cachePath(dir, failed)), face, face + "2.tmp"}
	e.Close()

	e = open(t, dir, net, nil)

	for _, path := range plain {
		assert.NoFileExists(t, path)
	}
	assert.Equal(t, "sent", contentOf(t, e, stored(t, e, sent).Path))
	assert.EqualValues(t, 4, stored(t, e, sent).Size)
	picture, _, err := e.st.Picture(ctx, chatID)
	require.NoError(t, err)
	assert.Equal(t, "face", contentOf(t, e, picture.Path))
	_, err = e.Retry(ctx, failed)
	require.NoError(t, err)
	assert.Equal(t, "failed", string(net.Files()[1].Data))
}

// A restored file can belong to several messages.
func TestAFileOfTwoMessagesIsSealedForBoth(t *testing.T) {
	e, net, dir := loggedIn(t)
	chatID := chatWith(t, e, net)
	var ids []string
	for range 2 {
		id, err := e.SendFile(ctx, chatID, source(t, "same"), "photo", "image/jpeg", "a.jpg", store.MediaInfo{})
		require.NoError(t, err)
		ids = append(ids, id)
	}
	shared := filepath.Join(dir, "media", "restored-1")
	require.NoError(t, os.WriteFile(shared, []byte("same"), 0o600))
	for _, id := range ids {
		_, err := e.st.SetMediaPath(ctx, id, shared, 4, 1)
		require.NoError(t, err)
	}
	e.Close()

	e = open(t, dir, net, nil)

	for _, id := range ids {
		assert.Equal(t, "same", contentOf(t, e, stored(t, e, id).Path))
	}
	assert.NoFileExists(t, shared)
}

// The app reads files with the key it gave; without one they get a key of their own.
func TestFilesAreSealedWithTheGivenKey(t *testing.T) {
	net, dir := fakenet.New(), t.TempDir()
	key := make([]byte, sealed.KeySize)
	key[0] = 7
	e, err := Open(ctx, Config{DataDir: dir, Key: make([]byte, 32), FileKey: key, Network: net})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	path := filepath.Join(dir, "a"+sealed.Suffix)
	require.NoError(t, e.Files().WriteFile(path, []byte("content")))
	box, err := sealed.New(key)
	require.NoError(t, err)
	content, err := box.ReadFile(path)
	require.NoError(t, err)
	assert.Equal(t, "content", string(content))
}
