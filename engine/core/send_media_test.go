package core

import (
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/table"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"

	"unifiedmessenger/engine/fakenet"
	"unifiedmessenger/engine/localmatrix"
	"unifiedmessenger/engine/store"
)

// source writes a file the owner picked. Its name must reach no log or error.
func source(t *testing.T, content string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), "marker-source")
	require.NoError(t, os.WriteFile(path, []byte(content), 0o600))
	return path
}

// sparse is a file of the given size that takes no room.
func sparse(t *testing.T, size int64) string {
	t.Helper()
	path := source(t, "")
	require.NoError(t, os.Truncate(path, size))
	return path
}

// chatWith makes a chat with one incoming message and returns its ID.
func chatWith(t *testing.T, e *Engine, net *fakenet.Network) string {
	t.Helper()
	net.Deliver("c1", "m1", "bob", "hi")
	return onlyChat(t, e).ID
}

// encryptedChat adds an end-to-end encrypted chat and returns its ID.
func encryptedChat(t *testing.T, e *Engine, net *fakenet.Network) string {
	t.Helper()
	net.DeliverEmptyChat("e1", table.ENCRYPTED_OVER_WA_ONE_TO_ONE)
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	i := slices.IndexFunc(chats, func(c store.Chat) bool { return c.Name == "e1" })
	require.GreaterOrEqual(t, i, 0)
	return chats[i].ID
}

func message(t *testing.T, e *Engine, chatID, messageID string) store.Message {
	t.Helper()
	list := messages(t, e, chatID)
	i := slices.IndexFunc(list, func(m store.Message) bool { return m.ID == messageID })
	require.GreaterOrEqual(t, i, 0, "message %s is not stored", messageID)
	return list[i]
}

// failedFile sends a file that does not leave.
func failedFile(t *testing.T, e *Engine, net *fakenet.Network, chatID, content string) string {
	t.Helper()
	net.FailSends(true)
	messageID, err := e.SendFile(ctx, chatID, source(t, content), "photo", "image/jpeg", "a.jpg")
	require.NoError(t, err)
	require.Equal(t, "failed", message(t, e, chatID, messageID).Status)
	net.FailSends(false)
	return messageID
}

func TestSendFileStoresAndDelivers(t *testing.T) {
	e, net, dir := loggedIn(t)
	chatID := chatWith(t, e, net)

	messageID, err := e.SendFile(ctx, chatID, source(t, "picture"), "photo", "image/jpeg", "holiday.jpg")

	require.NoError(t, err)
	assert.Equal(t, []fakenet.SentFile{{MsgType: event.MsgImage, Name: "holiday.jpg", Body: "holiday.jpg",
		MIME: "image/jpeg", Data: []byte("picture")}}, net.Files())
	m := message(t, e, chatID, messageID)
	assert.Equal(t, "sent", m.Status)
	assert.True(t, m.FromMe)
	assert.Equal(t, "holiday.jpg", m.Body)
	path := cachePath(dir, messageID)
	assert.Equal(t, &store.Media{Kind: "photo", Name: "holiday.jpg", MIME: "image/jpeg", Size: 7, Path: path}, m.Media)
	info, err := os.Stat(path)
	require.NoError(t, err)
	assert.Equal(t, fs.FileMode(0o600), info.Mode().Perm())
	assert.Equal(t, []string{filepath.Base(path)}, cached(t, dir), "only the copy")
	assert.Equal(t, "holiday.jpg", onlyChat(t, e).Preview)
	fetched, err := e.FetchMedia(ctx, messageID, nil)
	require.NoError(t, err)
	assert.Equal(t, path, fetched, "our own file needs no download")
}

func TestSendFileKinds(t *testing.T) {
	for _, c := range []struct {
		kind, mime, sentKind string
		msgType              event.MessageType
		voice                bool
	}{
		{"photo", "image/png", "photo", event.MsgImage, false},
		{"video", "video/webm", "video", event.MsgVideo, false},
		{"audio", "audio/mpeg", "audio", event.MsgAudio, false},
		{"voice", "audio/mp4", "voice", event.MsgAudio, true},
		{"file", "application/pdf", "file", event.MsgFile, false},
		{"file", "", "file", event.MsgFile, false},
		{"photo", "image/heic", "file", event.MsgFile, false},
		{"video", "video/x-msvideo", "file", event.MsgFile, false},
		{"audio", "audio/flac", "file", event.MsgFile, false},
		{"voice", "audio/aac", "file", event.MsgFile, false},
		{"hologram", "image/png", "file", event.MsgFile, false},
	} {
		t.Run(c.kind+" "+c.mime, func(t *testing.T) {
			e, net, _ := loggedIn(t)
			chatID := chatWith(t, e, net)

			messageID, err := e.SendFile(ctx, chatID, source(t, "x"), c.kind, c.mime, "n")

			require.NoError(t, err)
			assert.Equal(t, []fakenet.SentFile{{MsgType: c.msgType, Name: "n", Body: "n", MIME: c.mime,
				Voice: c.voice, EncryptedVoice: c.voice, Data: []byte("x")}}, net.Files())
			m := message(t, e, chatID, messageID)
			assert.Equal(t, "sent", m.Status)
			assert.Equal(t, c.sentKind, m.Media.Kind)
		})
	}
}

// Encrypted chats take fewer video types.
func TestSendFileKindsFollowTheChat(t *testing.T) {
	e, net, _ := loggedIn(t)
	chatWith(t, e, net)
	chatID := encryptedChat(t, e, net)

	messageID, err := e.SendFile(ctx, chatID, source(t, "x"), "video", "video/webm", "n")

	require.NoError(t, err)
	m := message(t, e, chatID, messageID)
	assert.Equal(t, "sent", m.Status)
	assert.Equal(t, "file", m.Media.Kind)
}

func TestSendSurvivesDeletedSource(t *testing.T) {
	e, net, dir := loggedIn(t)
	chatID := chatWith(t, e, net)
	path := source(t, "picture")
	net.FailSends(true)
	failed, err := e.SendFile(ctx, chatID, path, "photo", "image/jpeg", "a.jpg")
	require.NoError(t, err)
	require.NoError(t, os.Remove(path))
	net.FailSends(false)

	messageID, err := e.Retry(ctx, failed)

	require.NoError(t, err)
	require.Len(t, net.Files(), 1)
	assert.Equal(t, "picture", string(net.Files()[0].Data))
	assert.NotEqual(t, failed, messageID)
	list := messages(t, e, chatID)
	require.Len(t, list, 2, "the new message replaces the failed one")
	m := message(t, e, chatID, messageID)
	assert.Equal(t, "sent", m.Status)
	assert.Equal(t, &store.Media{Kind: "photo", Name: "a.jpg", MIME: "image/jpeg", Size: 7,
		Path: cachePath(dir, failed)}, m.Media)
	assert.Equal(t, []string{filepath.Base(cachePath(dir, failed))}, cached(t, dir))
}

func TestEmptyOrUnreadableSourceSendsNothing(t *testing.T) {
	locked := source(t, "secret")
	require.NoError(t, os.Chmod(locked, 0))
	for name, path := range map[string]string{
		"empty":      source(t, ""),
		"missing":    filepath.Join(t.TempDir(), "marker-missing"),
		"directory":  t.TempDir(),
		"unreadable": locked,
		"a device":   "/dev/zero",
	} {
		t.Run(name, func(t *testing.T) {
			if name == "unreadable" && os.Geteuid() == 0 {
				t.Skip("root reads everything")
			}
			e, net, dir := loggedIn(t)
			chatID := chatWith(t, e, net)

			_, err := e.SendFile(ctx, chatID, path, "file", "text/plain", "n")

			require.Error(t, err)
			assert.NotContains(t, err.Error(), path)
			assert.NotContains(t, err.Error(), "marker-")
			assert.Zero(t, net.Attempts())
			assert.Len(t, messages(t, e, chatID), 1)
			assert.Empty(t, cached(t, dir))
		})
	}
}

func TestTooLarge(t *testing.T) {
	e, net, dir := loggedIn(t)
	plain := chatWith(t, e, net)
	encrypted := encryptedChat(t, e, net)

	for chatID, size := range map[string]int64{plain: 25_000_001, encrypted: 100_000_001} {
		_, err := e.SendFile(ctx, chatID, sparse(t, size), "file", "application/zip", "n")

		require.ErrorIs(t, err, ErrTooLarge)
	}
	assert.Zero(t, net.Attempts())
	assert.Len(t, messages(t, e, plain), 1)
	assert.Empty(t, messages(t, e, encrypted))
	assert.Empty(t, cached(t, dir))

	for chatID, size := range map[string]int64{plain: 25_000_000, encrypted: 25_000_001} {
		messageID, err := e.SendFile(ctx, chatID, sparse(t, size), "file", "application/zip", "n")

		require.NoError(t, err)
		assert.Equal(t, "sent", message(t, e, chatID, messageID).Status)
	}
}

func TestSendFileToUnknownChat(t *testing.T) {
	e, net, dir := loggedIn(t)

	_, err := e.SendFile(ctx, "!nope:local", source(t, "x"), "file", "text/plain", "n")

	require.ErrorIs(t, err, ErrUnknownChat)
	assert.Zero(t, net.Attempts())
	assert.Empty(t, cached(t, dir))
}

func TestSendFileOnRequestIsRefused(t *testing.T) {
	e, net, dir := loggedIn(t)
	chatID := chatWith(t, e, net)
	failed := failedFile(t, e, net, chatID, "x")
	require.NoError(t, e.st.SetRequest(ctx, chatID, true))

	_, err := e.SendFile(ctx, chatID, source(t, "y"), "file", "text/plain", "n")
	require.ErrorIs(t, err, ErrRequest)
	_, err = e.Retry(ctx, failed)
	require.ErrorIs(t, err, ErrRequest)

	assert.Equal(t, 1, net.Attempts())
	assert.Len(t, cached(t, dir), 1)
	assert.Equal(t, "failed", message(t, e, chatID, failed).Status)
}

func TestSendingWhileHaltedIsRefused(t *testing.T) {
	e, net, dir := loggedIn(t)
	chatID := chatWith(t, e, net)
	failed := failedFile(t, e, net, chatID, "x")
	e.halt("checkpoint")

	_, err := e.SendFile(ctx, chatID, source(t, "y"), "file", "text/plain", "n")
	require.ErrorIs(t, err, ErrHalted)
	_, err = e.Retry(ctx, failed)
	require.ErrorIs(t, err, ErrHalted)

	assert.Equal(t, 1, net.Attempts())
	assert.Len(t, cached(t, dir), 1)
	assert.Equal(t, "failed", message(t, e, chatID, failed).Status)
}

func TestDownloadMediaRejectsPathEscape(t *testing.T) {
	e, _, dir := loggedIn(t)
	media := filepath.Join(dir, "media")
	require.NoError(t, os.MkdirAll(filepath.Join(media, "capture"), 0o700))
	for _, path := range []string{"secret", "media/abc", "media/capture/shot"} {
		require.NoError(t, os.WriteFile(filepath.Join(dir, path), []byte("content"), 0o600))
	}
	require.NoError(t, os.Symlink(filepath.Join(dir, "secret"), filepath.Join(media, "link")))
	bot := e.matrix().BotIntent()
	read := func(uri string, writable bool) (data []byte, err error) {
		err = bot.DownloadMediaToFile(ctx, id.ContentURIString(uri), nil, writable, func(f *os.File) error {
			data = make([]byte, 7)
			_, err := f.Read(data)
			return err
		})
		return data, err
	}

	data, err := bot.DownloadMedia(ctx, "mxc://local/fabc", nil)
	require.NoError(t, err)
	assert.Equal(t, "content", string(data))
	data, err = read("mxc://local/fabc", false)
	require.NoError(t, err)
	assert.Equal(t, "content", string(data))
	_, err = read("mxc://local/fabc", true)
	assert.Error(t, err, "the cached file is not for writing")

	for _, uri := range []string{
		"mxc://local/f../secret",
		"mxc://local/f" + filepath.Join(dir, "secret"),
		"mxc://local/fcapture/shot",
		"mxc://local/fcapture",
		"mxc://local/flink",
		"mxc://local/f..",
		"mxc://local/f.",
		"mxc://local/f",
		"mxc://local/fnothing",
		"mxc://local/mabc",
		"mxc://local/none",
		"mxc://example.org/fabc",
	} {
		data, err := bot.DownloadMedia(ctx, id.ContentURIString(uri), nil)
		assert.Error(t, err, uri)
		assert.Empty(t, data, uri)
		_, err = read(uri, false)
		assert.Error(t, err, uri)
	}
}

func TestRetryOnlyFailed(t *testing.T) {
	net, s := fakenet.New(), &sink{}
	e := open(t, t.TempDir(), net, s)
	require.NoError(t, net.AddLogin(ctx))
	sent := sendTo(t, e, net, "sent")
	net.TimeoutSends(true)
	unknown, err := e.Send(ctx, sent.ChatID, "unknown")
	require.NoError(t, err)
	net.TimeoutSends(false)
	net.FailSends(true)
	failed, err := e.Send(ctx, sent.ChatID, "yo")
	require.NoError(t, err)
	net.FailSends(false)

	for _, messageID := range []string{sent.ID, unknown, "$nothing", messages(t, e, sent.ChatID)[0].ID} {
		_, err = e.Retry(ctx, messageID)
		require.ErrorIs(t, err, ErrNotFailed)
	}
	require.Equal(t, []string{"sent"}, net.Sent())

	messageID, err := e.Retry(ctx, failed)

	require.NoError(t, err)
	assert.Equal(t, []string{"sent", "yo"}, net.Sent())
	m := message(t, e, sent.ChatID, messageID)
	assert.Equal(t, "sent", m.Status)
	assert.Equal(t, "yo", m.Body)
	assert.Nil(t, m.Media)
	assert.Len(t, messages(t, e, sent.ChatID), 4)
	assert.True(t, s.has(localmatrix.Event{Type: "message", ChatID: sent.ChatID, MessageID: failed}),
		"the app is told that the failed one is gone")
}

func TestDoubleRetrySendsOnce(t *testing.T) {
	e, net, _ := loggedIn(t)
	chatID := chatWith(t, e, net)
	failed := failedFile(t, e, net, chatID, "x")

	var mu sync.Mutex
	var results []error
	var wg sync.WaitGroup
	start := make(chan struct{})
	for range 8 {
		wg.Go(func() {
			<-start
			_, err := e.Retry(ctx, failed)
			mu.Lock()
			defer mu.Unlock()
			results = append(results, err)
		})
	}
	close(start)
	wg.Wait()
	_, err := e.Retry(ctx, failed)

	require.ErrorIs(t, err, ErrNotFailed)
	assert.Len(t, slices.DeleteFunc(results, func(err error) bool { return err != nil }), 1)
	assert.Len(t, net.Files(), 1)
	assert.Equal(t, 2, net.Attempts(), "the failed send and one retry")
	assert.Len(t, messages(t, e, chatID), 2)
}

func TestRetryWithoutTheFileSendsNothing(t *testing.T) {
	e, net, dir := loggedIn(t)
	chatID := chatWith(t, e, net)
	failed := failedFile(t, e, net, chatID, "x")
	require.NoError(t, os.Remove(cachePath(dir, failed)))

	_, err := e.Retry(ctx, failed)

	require.ErrorIs(t, err, ErrMediaGone)
	assert.Equal(t, 1, net.Attempts())
	assert.Equal(t, "failed", message(t, e, chatID, failed).Status)
}

func TestFailedSendKeepsItsFile(t *testing.T) {
	e, net, dir := loggedIn(t)
	chatID := chatWith(t, e, net)
	failed := failedFile(t, e, net, chatID, "x")
	e.mediaLimit = 0

	paths, err := e.st.EvictMedia(ctx, e.mediaLimit)

	require.NoError(t, err)
	assert.Empty(t, paths)
	assert.FileExists(t, cachePath(dir, failed))
}

func TestUncertainFailureIsUnknown(t *testing.T) {
	e, net, dir := loggedIn(t)
	chatID := chatWith(t, e, net)
	net.TimeoutSends(true)

	messageID, err := e.SendFile(ctx, chatID, source(t, "x"), "photo", "image/jpeg", "a.jpg")

	require.NoError(t, err)
	require.Equal(t, "unknown", message(t, e, chatID, messageID).Status)
	net.TimeoutSends(false)
	_, err = e.Retry(ctx, messageID)
	require.ErrorIs(t, err, ErrNotFailed)
	e.Close()
	open(t, dir, net, nil)
	time.Sleep(200 * time.Millisecond)
	assert.Equal(t, 1, net.Attempts(), "never sent again by itself")
}

func TestInterruptedSendIsUnknownOnReopen(t *testing.T) {
	e, net, dir := loggedIn(t)
	chatID := chatWith(t, e, net)
	release := net.HoldSends()
	defer release()
	done := make(chan struct{})
	go func() {
		defer close(done)
		_, _ = e.SendFile(ctx, chatID, source(t, "x"), "photo", "image/jpeg", "a.jpg")
	}()
	require.Eventually(t, func() bool { return net.Attempts() == 1 }, 5*time.Second, time.Millisecond)

	e.Close()
	e = open(t, dir, net, nil)

	list := messages(t, e, chatID)
	require.Len(t, list, 2)
	assert.Equal(t, "unknown", list[1].Status)
	assert.FileExists(t, cachePath(dir, list[1].ID))
	_, err := e.Retry(ctx, list[1].ID)
	require.ErrorIs(t, err, ErrNotFailed)
	release()
	<-done
	assert.Equal(t, 1, net.Attempts())
}

func TestSendingLogsNoFileName(t *testing.T) {
	e, net, dir := loggedIn(t)
	chatID := chatWith(t, e, net)
	_, err := e.SendFile(ctx, chatID, source(t, "x"), "file", "text/plain", "marker-name")
	require.NoError(t, err)
	net.FailSends(true)
	failed, err := e.SendFile(ctx, chatID, source(t, "x"), "voice", "audio/mp4", "marker-failed")
	require.NoError(t, err)
	_, err = e.Retry(ctx, failed)
	require.NoError(t, err)
	e.Close()

	data, err := os.ReadFile(filepath.Join(dir, "engine.log"))
	require.NoError(t, err)
	require.NotEmpty(t, data)
	assert.NotContains(t, string(data), "marker-")
}

// A crash can leave a file that no message has, such as an unsent photo.
func TestOpenSweepsUnreferencedFiles(t *testing.T) {
	e, net, dir := loggedIn(t)
	chatID := chatWith(t, e, net)
	sent, err := e.SendFile(ctx, chatID, source(t, "sent"), "photo", "image/jpeg", "a.jpg")
	require.NoError(t, err)
	failed := failedFile(t, e, net, chatID, "failed")
	media := filepath.Join(dir, "media")
	require.NoError(t, os.MkdirAll(filepath.Join(media, "capture"), 0o700))
	orphans := []string{cachePath(dir, "$gone"), filepath.Join(media, "123.tmp"), filepath.Join(media, "other")}
	captures := []string{filepath.Join(media, "capture", "shot.jpg"), filepath.Join(media, "capture", "half.tmp")}
	for _, path := range slices.Concat(orphans, captures) {
		require.NoError(t, os.WriteFile(path, []byte("x"), 0o600))
	}
	e.Close()
	// The same directory under another name, so the stored paths differ from the
	// ones listed. No file of a message may go for that.
	link := filepath.Join(t.TempDir(), "link")
	require.NoError(t, os.Symlink(dir, link))

	e = open(t, link, net, nil)

	for _, path := range orphans {
		assert.NoFileExists(t, path)
	}
	for _, path := range append(captures, cachePath(dir, sent), cachePath(dir, failed)) {
		assert.FileExists(t, path)
	}
	_, err = e.Retry(ctx, failed)
	require.NoError(t, err)
	require.Len(t, net.Files(), 2)
	assert.Equal(t, "failed", string(net.Files()[1].Data))
}
