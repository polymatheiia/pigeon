package instagram_test

import (
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"unifiedmessenger/engine/core"
	"unifiedmessenger/engine/fakeig"
	"unifiedmessenger/engine/store"
)

func (a *account) waitMessages(t *testing.T, chatID string, n int) []store.Message {
	t.Helper()
	var list []store.Message
	require.Eventually(t, func() bool {
		var err error
		list, err = a.e.Messages(ctx, chatID, 0, "")
		return err == nil && len(list) == n
	}, 5*time.Second, 10*time.Millisecond)
	return list
}

func TestPhotoVideoVoiceFileKeepReferences(t *testing.T) {
	a := newAccount(t)
	media := []fakeig.Media{
		{Kind: "photo", Name: "a.jpg", MIME: "image/jpeg", Size: 11, Ref: []byte("ref-photo")},
		{Kind: "video", Name: "b.mp4", MIME: "video/mp4", Size: 22, Ref: []byte("ref-video")},
		{Kind: "voice", Name: "c.m4a", MIME: "audio/mp4", Size: 33, Ref: []byte("ref-voice")},
		{Kind: "audio", Name: "d.mp3", MIME: "audio/mpeg", Size: 44, Ref: []byte("ref-audio")},
		{Kind: "file", Name: "e.pdf", MIME: "application/pdf", Size: 55, Ref: []byte("ref-file")},
	}
	for i, m := range media {
		a.net.DeliverMedia("bob", "m"+string(rune('1'+i)), "bob", m)
	}
	list := a.waitMessages(t, a.onlyChat(t).ID, len(media))

	byRef := map[string]*store.Media{}
	for _, m := range list {
		require.NotNil(t, m.Media)
		byRef[string(m.Media.Ref)] = m.Media
	}
	for _, want := range media {
		got := byRef[string(want.Ref)]
		require.NotNil(t, got, want.Kind)
		assert.Equal(t, want.Kind, got.Kind)
		assert.Equal(t, want.Name, got.Name)
		assert.Equal(t, want.MIME, got.MIME)
		assert.Equal(t, want.Size, got.Size)
		assert.Empty(t, got.Path, "nothing is downloaded before it is asked for")
	}
	assert.Empty(t, a.net.Downloads())
}

func TestFetchWritesTheFileOnce(t *testing.T) {
	a := newAccount(t)
	a.net.SetFile("ref-photo", []byte("pixels"))
	a.net.DeliverMedia("bob", "m1", "bob", fakeig.Media{Kind: "photo", Name: "a.jpg", MIME: "image/jpeg", Size: 6, Ref: []byte("ref-photo")})
	list := a.waitMessages(t, a.onlyChat(t).ID, 1)

	path, err := a.e.FetchMedia(ctx, list[0].ID, nil)
	require.NoError(t, err)
	data, err := os.ReadFile(path)
	require.NoError(t, err)
	assert.Equal(t, "pixels", string(data))

	again, err := a.e.FetchMedia(ctx, list[0].ID, nil)
	require.NoError(t, err)
	assert.Equal(t, path, again)
	assert.Len(t, a.net.Downloads(), 1, "the second fetch makes no request")
}

func TestAFileInstagramNoLongerHasIsGone(t *testing.T) {
	a := newAccount(t)
	a.net.DeliverMedia("bob", "m1", "bob", fakeig.Media{Kind: "photo", Name: "a.jpg", MIME: "image/jpeg", Size: 6, Ref: []byte("gone")})
	list := a.waitMessages(t, a.onlyChat(t).ID, 1)
	_, err := a.e.FetchMedia(ctx, list[0].ID, nil)
	require.Error(t, err)
	halted, _ := a.e.Halted()
	assert.False(t, halted)
}

func sparse(t *testing.T, size int64) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "f")
	f, err := os.Create(path)
	require.NoError(t, err)
	require.NoError(t, f.Truncate(size))
	require.NoError(t, f.Close())
	return path
}

func TestSendEachKind(t *testing.T) {
	a := newAccount(t)
	chat := a.chat(t)
	for _, c := range []struct{ kind, mime, name string }{
		{"photo", "image/jpeg", "a.jpg"},
		{"video", "video/mp4", "b.mp4"},
		{"voice", "audio/mp4", "voice.m4a"},
		{"audio", "audio/mpeg", "d.mp3"},
	} {
		_, err := a.e.SendFile(ctx, chat, sparse(t, 10), c.kind, c.mime, c.name, store.MediaInfo{})
		require.NoError(t, err, c.kind)
	}
	require.Eventually(t, func() bool { return len(a.net.Files()) == 4 }, 5*time.Second, 10*time.Millisecond)

	voices := 0
	types := map[string]string{}
	for _, f := range a.net.Files() {
		types[f.Name] = string(f.MsgType)
		if f.Voice {
			voices++
		}
	}
	assert.Equal(t, 1, voices, "only the voice note carries the voice flag")
	assert.Equal(t, "m.image", types["a.jpg"])
	assert.Equal(t, "m.video", types["b.mp4"])
	assert.Equal(t, "m.audio", types["voice.m4a"])
	assert.Equal(t, "m.audio", types["d.mp3"])
}

// A web session has no documents: Instagram's connector lists photos, video,
// audio and voice for it, and no generic file. The engine says so before it
// copies anything, and nothing is left behind.
func TestAFileThatIsNotMediaIsRefusedBeforeCopy(t *testing.T) {
	a := newAccount(t)
	chat := a.chat(t)
	for _, c := range []struct{ kind, mime, name string }{
		{"file", "application/pdf", "e.pdf"},
		// A kind the chat takes, in a format it does not: it would go as a file.
		{"photo", "image/heic", "a.heic"},
	} {
		_, err := a.e.SendFile(ctx, chat, sparse(t, 10), c.kind, c.mime, c.name, store.MediaInfo{})
		require.Error(t, err, c.kind)
		assert.Contains(t, err.Error(), "takes no files")
	}
	list, err := a.e.Messages(ctx, chat, 0, "")
	require.NoError(t, err)
	assert.Len(t, list, 1, "no row for a refused file")
	assert.Equal(t, 0, a.net.Attempts())
}

func TestPhotoOver25MBIsRefusedBeforeCopy(t *testing.T) {
	a := newAccount(t)
	chat := a.chat(t)
	_, err := a.e.SendFile(ctx, chat, sparse(t, 25_000_001), "photo", "image/jpeg", "big.jpg", store.MediaInfo{})
	require.ErrorIs(t, err, core.ErrTooLarge)
	list, err := a.e.Messages(ctx, chat, 0, "")
	require.NoError(t, err)
	assert.Len(t, list, 1, "no row for the refused file")
	assert.Equal(t, 0, a.net.Attempts())
	_, err = a.e.SendFile(ctx, chat, sparse(t, 25_000_000), "photo", "image/jpeg", "ok.jpg", store.MediaInfo{})
	assert.NoError(t, err)
}

func TestEmptyAndMissingFilesAreRefused(t *testing.T) {
	a := newAccount(t)
	chat := a.chat(t)
	_, err := a.e.SendFile(ctx, chat, sparse(t, 0), "photo", "image/jpeg", "empty.jpg", store.MediaInfo{})
	assert.Error(t, err)
	_, err = a.e.SendFile(ctx, chat, filepath.Join(t.TempDir(), "nothing"), "photo", "image/jpeg", "x.jpg", store.MediaInfo{})
	assert.Error(t, err)
	assert.Equal(t, 0, a.net.Attempts())
}

func TestSendIsNotRepeatedByItself(t *testing.T) {
	a := newAccount(t)
	chat := a.chat(t)
	a.net.FailSends(true)
	_, err := a.e.Send(ctx, chat, "x")
	require.NoError(t, err)
	require.Eventually(t, func() bool { return a.net.Attempts() == 1 }, 5*time.Second, 10*time.Millisecond)
	time.Sleep(300 * time.Millisecond)
	assert.Equal(t, 1, a.net.Attempts())
}
