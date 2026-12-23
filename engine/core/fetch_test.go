package core

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"testing/iotest"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"
	"maunium.net/go/mautrix"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"
	"maunium.net/go/mautrix/mediaproxy"

	"pigeon/engine/fakenet"
	"pigeon/engine/sealed"
	"pigeon/engine/store"
)

type respond = func(context.Context) (mediaproxy.GetMediaResponse, error)

// fakeDownload stands in for the network's download.
type fakeDownload struct {
	calls   atomic.Int32
	respond respond
}

func (f *fakeDownload) download(ctx context.Context, _ networkid.MediaID, _ map[string]string) (mediaproxy.GetMediaResponse, error) {
	f.calls.Add(1)
	return f.respond(ctx)
}

func fileData(content string) *mediaproxy.GetMediaResponseData {
	return &mediaproxy.GetMediaResponseData{
		Reader:        io.NopCloser(strings.NewReader(content)),
		ContentLength: int64(len(content)),
	}
}

func serve(content string) respond {
	return func(context.Context) (mediaproxy.GetMediaResponse, error) { return fileData(content), nil }
}

func fail(err error) respond {
	return func(context.Context) (mediaproxy.GetMediaResponse, error) { return nil, err }
}

// stalled sends half a file and then waits, until release is closed or the
// request is cancelled.
type stalled struct {
	ctx     context.Context
	release chan struct{}
	step    int
}

func (s *stalled) Read(p []byte) (int, error) {
	s.step++
	switch s.step {
	case 1:
		return copy(p, "half"), nil
	case 2:
		select {
		case <-s.release:
			return copy(p, "full"), nil
		case <-s.ctx.Done():
			return 0, s.ctx.Err()
		}
	}
	return 0, io.EOF
}

func stall(release chan struct{}) respond {
	return func(ctx context.Context) (mediaproxy.GetMediaResponse, error) {
		return &mediaproxy.GetMediaResponseData{
			Reader:        io.NopCloser(&stalled{ctx: ctx, release: release}),
			ContentLength: 8,
		}, nil
	}
}

// addFile stores a received message with a file.
func addFile(t *testing.T, e *Engine, chatID, messageID string, media store.Media) {
	t.Helper()
	_, err := e.st.UpsertMessage(ctx, store.Message{
		ID:          messageID,
		ChatID:      chatID,
		SenderID:    "@um_bob:local",
		TimestampMS: time.Now().UnixMilli(),
		Media:       &media,
	})
	require.NoError(t, err)
}

func photo() store.Media {
	return store.Media{Kind: "photo", Name: "a.jpg", MIME: "image/jpeg", Size: 8, Ref: []byte("ref")}
}

// withFile returns a logged-in engine holding the file message $f1.
func withFile(t *testing.T, response respond) (*Engine, *fakeDownload, string) {
	t.Helper()
	e, net, dir := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	addFile(t, e, onlyChat(t, e).ID, "$f1", photo())
	fake := &fakeDownload{respond: response}
	e.download = fake.download
	return e, fake, dir
}

func stored(t *testing.T, e *Engine, messageID string) store.Media {
	t.Helper()
	media, found, err := e.st.Media(ctx, messageID)
	require.NoError(t, err)
	require.True(t, found)
	return media
}

func cachePath(dir, messageID string) string {
	sum := sha256.Sum256([]byte(messageID))
	return filepath.Join(dir, "media", hex.EncodeToString(sum[:])+sealed.Suffix)
}

// contentOf reads a file the engine keeps, which must be sealed.
func contentOf(t *testing.T, e *Engine, path string) string {
	t.Helper()
	require.True(t, sealed.Is(path), "kept in the open")
	raw, err := os.ReadFile(path)
	require.NoError(t, err)
	content, err := e.Files().ReadFile(path)
	require.NoError(t, err)
	require.NotContains(t, string(raw), string(content))
	return string(content)
}

func cached(t *testing.T, dir string) []string {
	t.Helper()
	entries, err := os.ReadDir(filepath.Join(dir, "media"))
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	}
	require.NoError(t, err)
	names := []string{}
	for _, entry := range entries {
		names = append(names, entry.Name())
	}
	return names
}

type fetched struct {
	path string
	err  error
}

func fetchInBackground(ctx context.Context, e *Engine, messageID string) <-chan fetched {
	result := make(chan fetched, 1)
	go func() {
		path, err := e.FetchMedia(ctx, messageID, nil)
		result <- fetched{path, err}
	}()
	return result
}

func await(t *testing.T, result <-chan fetched) fetched {
	t.Helper()
	select {
	case r := <-result:
		return r
	case <-time.After(5 * time.Second):
		t.Fatal("the fetch did not return")
		return fetched{}
	}
}

// waitForCallers waits until n callers share the download of messageID.
func waitForCallers(t *testing.T, e *Engine, messageID string, n int) {
	t.Helper()
	require.Eventually(t, func() bool {
		e.mediaMu.Lock()
		defer e.mediaMu.Unlock()
		f := e.fetches[messageID]
		return f != nil && len(f.waiters) == n
	}, 5*time.Second, time.Millisecond)
}

// waitForRequest waits until the network has been asked.
func waitForRequest(t *testing.T, fake *fakeDownload) {
	t.Helper()
	require.Eventually(t, func() bool { return fake.calls.Load() == 1 }, 5*time.Second, time.Millisecond)
}

// waitForHalf waits until half of the file has come.
func waitForHalf(t *testing.T, e *Engine, messageID string) {
	t.Helper()
	require.Eventually(t, func() bool {
		e.mediaMu.Lock()
		defer e.mediaMu.Unlock()
		f := e.fetches[messageID]
		return f != nil && f.received.Load() == 4
	}, 5*time.Second, time.Millisecond)
}

func TestFetchWritesFile(t *testing.T) {
	e, _, dir := withFile(t, serve("picture"))
	var done, total int64

	path, err := e.FetchMedia(ctx, "$f1", func(d, all int64) { done, total = d, all })

	require.NoError(t, err)
	assert.Equal(t, cachePath(dir, "$f1"), path)
	assert.Equal(t, "picture", contentOf(t, e, path))
	info, err := os.Stat(path)
	require.NoError(t, err)
	assert.Equal(t, fs.FileMode(0o600), info.Mode().Perm())
	media := stored(t, e, "$f1")
	assert.Equal(t, path, media.Path)
	assert.EqualValues(t, 7, media.Size, "the size of the content")
	assert.EqualValues(t, 7, done)
	assert.EqualValues(t, 7, total)
}

func TestFetchRunsFileCallback(t *testing.T) {
	e, _, _ := withFile(t, func(context.Context) (mediaproxy.GetMediaResponse, error) {
		return &mediaproxy.GetMediaResponseFile{Callback: func(f *os.File) (*mediaproxy.FileMeta, error) {
			_, err := f.WriteString("decrypted")
			return &mediaproxy.FileMeta{}, err
		}}, nil
	})

	path, err := e.FetchMedia(ctx, "$f1", nil)

	require.NoError(t, err)
	assert.Equal(t, "decrypted", contentOf(t, e, path))
	assert.EqualValues(t, 9, stored(t, e, "$f1").Size)
}

func TestSecondFetchMakesNoRequest(t *testing.T) {
	e, fake, _ := withFile(t, serve("picture"))
	first, err := e.FetchMedia(ctx, "$f1", nil)
	require.NoError(t, err)
	_, err = e.st.SetMediaPath(ctx, "$f1", first, 0, 1)
	require.NoError(t, err)

	second, err := e.FetchMedia(ctx, "$f1", nil)

	require.NoError(t, err)
	assert.Equal(t, first, second)
	assert.EqualValues(t, 1, fake.calls.Load())
	var usedMS int64
	require.NoError(t, e.db.QueryRow(ctx, "SELECT used_ms FROM um_media WHERE message_id = '$f1'").Scan(&usedMS))
	assert.Greater(t, usedMS, int64(1), "a cache hit is a use")
}

func TestCachedFileNeedsNoConnection(t *testing.T) {
	e, fake, _ := withFile(t, serve("picture"))
	first, err := e.FetchMedia(ctx, "$f1", nil)
	require.NoError(t, err)
	e.halt("checkpoint")

	second, err := e.FetchMedia(ctx, "$f1", nil)

	require.NoError(t, err)
	assert.Equal(t, first, second)
	assert.EqualValues(t, 1, fake.calls.Load())
}

func TestMissingFileIsFetchedAgain(t *testing.T) {
	e, fake, _ := withFile(t, serve("picture"))
	path, err := e.FetchMedia(ctx, "$f1", nil)
	require.NoError(t, err)
	require.NoError(t, os.Remove(path))

	again, err := e.FetchMedia(ctx, "$f1", nil)

	require.NoError(t, err)
	assert.EqualValues(t, 2, fake.calls.Load())
	assert.FileExists(t, again)
}

func TestNoReferenceAndNoFileIsErrMediaGone(t *testing.T) {
	e, fake, dir := withFile(t, serve("picture"))
	sent := photo()
	sent.Ref, sent.Path = nil, filepath.Join(dir, "gone")
	addFile(t, e, onlyChat(t, e).ID, "$sent", sent)

	_, err := e.FetchMedia(ctx, "$sent", nil)

	require.ErrorIs(t, err, ErrMediaGone)
	assert.Empty(t, stored(t, e, "$sent").Path, "a missing file is not recorded")
	assert.Zero(t, fake.calls.Load())
}

func TestUnknownMessageIsErrMediaGone(t *testing.T) {
	e, fake, _ := withFile(t, serve("picture"))

	_, err := e.FetchMedia(ctx, "$nothing", nil)

	require.ErrorIs(t, err, ErrMediaGone)
	assert.Zero(t, fake.calls.Load())
}

func TestConcurrentFetchesDownloadOnce(t *testing.T) {
	release := make(chan struct{})
	e, fake, _ := withFile(t, stall(release))
	var results []<-chan fetched
	for range 3 {
		results = append(results, fetchInBackground(ctx, e, "$f1"))
	}
	waitForCallers(t, e, "$f1", 3)
	close(release)

	for _, result := range results {
		r := await(t, result)
		require.NoError(t, r.err)
		assert.NotEmpty(t, r.path)
	}
	assert.EqualValues(t, 1, fake.calls.Load())
}

func TestEveryCallerGetsProgress(t *testing.T) {
	release := make(chan struct{})
	e, _, _ := withFile(t, stall(release))
	var mu sync.Mutex
	last := map[int]string{}
	var wg sync.WaitGroup
	for caller := range 2 {
		wg.Go(func() {
			_, err := e.FetchMedia(ctx, "$f1", func(done, total int64) {
				mu.Lock()
				defer mu.Unlock()
				last[caller] = fmt.Sprintf("%d/%d", done, total)
			})
			assert.NoError(t, err)
		})
	}
	waitForCallers(t, e, "$f1", 2)
	close(release)
	wg.Wait()

	assert.Equal(t, map[int]string{0: "8/8", 1: "8/8"}, last)
}

func TestFailedFetchLeavesNoFile(t *testing.T) {
	broken := errors.New("connection reset")
	e, fake, dir := withFile(t, func(context.Context) (mediaproxy.GetMediaResponse, error) {
		return &mediaproxy.GetMediaResponseData{
			Reader: io.NopCloser(io.MultiReader(strings.NewReader("half"), iotest.ErrReader(broken))),
		}, nil
	})

	_, err := e.FetchMedia(ctx, "$f1", nil)

	require.ErrorIs(t, err, broken)
	assert.Empty(t, cached(t, dir))
	assert.Empty(t, stored(t, e, "$f1").Path)
	assert.EqualValues(t, 1, fake.calls.Load(), "not retried on its own")
}

// The library's errors can carry the file's address, and with it its name.
func TestFetchErrorHidesTheAddress(t *testing.T) {
	cause := &url.Error{Op: "Get", URL: "https://cdn.example/holiday.jpg?token=secret", Err: io.ErrUnexpectedEOF}
	e, _, _ := withFile(t, fail(fmt.Errorf("failed to send request: %w", cause)))

	_, err := e.FetchMedia(ctx, "$f1", nil)

	require.ErrorIs(t, err, io.ErrUnexpectedEOF)
	assert.NotContains(t, err.Error(), "holiday")
	assert.NotContains(t, err.Error(), "cdn.example")
}

func TestNotFoundIsErrMediaGone(t *testing.T) {
	for name, response := range map[string]respond{
		"not found":  fail(fmt.Errorf("%w: %w", mautrix.MNotFound.WithMessage("Media no longer exists"), io.EOF)),
		"no message": fail(bridgev2.ErrDirectMediaMessageNotFound),
		"from the callback": func(context.Context) (mediaproxy.GetMediaResponse, error) {
			return &mediaproxy.GetMediaResponseFile{Callback: func(*os.File) (*mediaproxy.FileMeta, error) {
				return &mediaproxy.FileMeta{}, mautrix.MNotFound
			}}, nil
		},
	} {
		t.Run(name, func(t *testing.T) {
			e, _, dir := withFile(t, response)
			_, err := e.FetchMedia(ctx, "$f1", nil)
			require.ErrorIs(t, err, ErrMediaGone)
			assert.Empty(t, cached(t, dir))
		})
	}
}

// WhatsApp says that the file must be asked from the phone again, which this
// app never does.
func TestReloadNeededIsMediaGone(t *testing.T) {
	e, _, dir := withFile(t, fail(mautrix.RespError{ErrCode: "COM.BEEPER.MEDIA_RELOAD_NEEDED", StatusCode: 404}))

	_, err := e.FetchMedia(ctx, "$f1", nil)

	require.ErrorIs(t, err, ErrMediaGone)
	assert.Empty(t, cached(t, dir))
}

func TestFetchHaltsOnAccountWarning(t *testing.T) {
	e, _, _ := withFile(t, fail(fmt.Errorf("refresh: %w", httpclient.ErrCheckpointRequired)))

	_, err := e.FetchMedia(ctx, "$f1", nil)

	// The halt it caused is what the caller is told.
	require.ErrorIs(t, err, ErrHalted)
	is, code := e.Halted()
	assert.True(t, is)
	assert.Equal(t, "checkpoint", code)
}

func TestHaltedMakesNoRequest(t *testing.T) {
	for name, stop := range map[string]struct {
		halt func(*Engine, string)
		want error
	}{
		"account warning": {(*Engine).halt, ErrHalted},
		"stopped":         {(*Engine).haltUntilRestart, ErrStopped},
	} {
		t.Run(name, func(t *testing.T) {
			e, fake, _ := withFile(t, serve("picture"))
			stop.halt(e, "checkpoint")

			_, err := e.FetchMedia(ctx, "$f1", nil)

			require.ErrorIs(t, err, stop.want)
			assert.Zero(t, fake.calls.Load())
		})
	}
}

func TestOpenRemovesTempFiles(t *testing.T) {
	dir, net := t.TempDir(), fakenet.New()
	require.NoError(t, os.MkdirAll(filepath.Join(dir, "media"), 0o700))
	require.NoError(t, os.WriteFile(filepath.Join(dir, "media", "123.tmp"), []byte("half"), 0o600))

	open(t, dir, net, nil)

	assert.Empty(t, cached(t, dir))
}

func TestCancelStopsFetch(t *testing.T) {
	e, fake, dir := withFile(t, stall(nil))
	first := fetchInBackground(ctx, e, "$f1")
	second := fetchInBackground(ctx, e, "$f1")
	waitForCallers(t, e, "$f1", 2)
	waitForHalf(t, e, "$f1")

	e.CancelMedia("$f1")

	require.ErrorIs(t, await(t, first).err, context.Canceled)
	require.ErrorIs(t, await(t, second).err, context.Canceled)
	assert.Empty(t, cached(t, dir))
	assert.Empty(t, stored(t, e, "$f1").Path)
	assert.EqualValues(t, 1, fake.calls.Load())

	// Asked for again, it is fetched again.
	fake.respond = serve("picture")
	_, err := e.FetchMedia(ctx, "$f1", nil)
	require.NoError(t, err)
	e.CancelMedia("$f1") // nothing to cancel
}

func TestACallerThatLeavesDoesNotStopTheOthers(t *testing.T) {
	release := make(chan struct{})
	e, fake, _ := withFile(t, stall(release))
	leaving, leave := context.WithCancel(ctx)
	first := fetchInBackground(leaving, e, "$f1")
	second := fetchInBackground(ctx, e, "$f1")
	waitForCallers(t, e, "$f1", 2)

	leave()
	require.ErrorIs(t, await(t, first).err, context.Canceled)
	close(release)

	r := await(t, second)
	require.NoError(t, r.err)
	assert.FileExists(t, r.path)
	assert.EqualValues(t, 1, fake.calls.Load())
}

// Nothing on screen asks for the file any more.
func TestTheLastCallerToLeaveStopsTheFetch(t *testing.T) {
	cancelled := make(chan struct{})
	e, fake, dir := withFile(t, func(ctx context.Context) (mediaproxy.GetMediaResponse, error) {
		<-ctx.Done()
		close(cancelled)
		return nil, ctx.Err()
	})
	leaving, leave := context.WithCancel(ctx)
	result := fetchInBackground(leaving, e, "$f1")
	waitForRequest(t, fake)

	leave()

	require.ErrorIs(t, await(t, result).err, context.Canceled)
	select {
	case <-cancelled:
	case <-time.After(5 * time.Second):
		t.Fatal("the download was not cancelled")
	}
	require.Eventually(t, func() bool { return len(cached(t, dir)) == 0 }, 5*time.Second, time.Millisecond)
}

// A cancelled download takes a moment to end. A caller in that moment gets a new
// one, after it.
func TestFetchAfterCancelWaitsForTheOldOne(t *testing.T) {
	release := make(chan struct{})
	e, fake, _ := withFile(t, func(context.Context) (mediaproxy.GetMediaResponse, error) {
		<-release
		return fileData("late"), nil
	})
	first := fetchInBackground(ctx, e, "$f1")
	waitForRequest(t, fake)
	e.CancelMedia("$f1")
	second := fetchInBackground(ctx, e, "$f1")
	time.Sleep(20 * time.Millisecond)
	assert.EqualValues(t, 1, fake.calls.Load(), "two downloads of one file")

	close(release)

	require.ErrorIs(t, await(t, first).err, context.Canceled, "a cancelled download is not kept")
	require.NoError(t, await(t, second).err)
	assert.EqualValues(t, 2, fake.calls.Load())
}

func TestHaltStopsFetch(t *testing.T) {
	e, _, dir := withFile(t, stall(nil))
	result := fetchInBackground(ctx, e, "$f1")
	waitForHalf(t, e, "$f1")

	e.halt("checkpoint")

	require.ErrorIs(t, await(t, result).err, ErrHalted)
	assert.Empty(t, cached(t, dir))
}

func TestCloseStopsFetch(t *testing.T) {
	e, fake, dir := withFile(t, stall(nil))
	result := fetchInBackground(ctx, e, "$f1")
	waitForHalf(t, e, "$f1")

	e.Close()

	// Close waited for it.
	assert.Empty(t, cached(t, dir))
	require.ErrorIs(t, await(t, result).err, context.Canceled)
	_, err := e.FetchMedia(ctx, "$f1", nil)
	require.Error(t, err)
	assert.EqualValues(t, 1, fake.calls.Load())
}

func TestUnsentDuringFetchLeavesNoFile(t *testing.T) {
	release := make(chan struct{})
	e, _, dir := withFile(t, stall(release))
	result := fetchInBackground(ctx, e, "$f1")
	waitForHalf(t, e, "$f1")

	unsend(t, e, onlyChat(t, e).ID, "$f1")
	close(release)

	require.ErrorIs(t, await(t, result).err, ErrMediaGone)
	assert.Empty(t, cached(t, dir))
}

// unsend delivers the removal of a message, as the bridge does.
func unsend(t *testing.T, e *Engine, chatID, messageID string) {
	t.Helper()
	_, err := e.matrix().BotIntent().SendMessage(ctx, id.RoomID(chatID), event.EventRedaction,
		&event.Content{Parsed: &event.RedactionEventContent{Redacts: id.EventID(messageID)}}, nil)
	require.NoError(t, err)
}

func TestDeleteRemovesCachedFile(t *testing.T) {
	t.Run("unsent message", func(t *testing.T) {
		e, _, dir := withFile(t, serve("picture"))
		_, err := e.FetchMedia(ctx, "$f1", nil)
		require.NoError(t, err)

		unsend(t, e, onlyChat(t, e).ID, "$f1")

		assert.Empty(t, cached(t, dir))
	})
	t.Run("deleted request", func(t *testing.T) {
		e, _, chat := withRequest(t)
		e.download = (&fakeDownload{respond: serve("picture")}).download
		addFile(t, e, chat.ID, "$f1", photo())
		path, err := e.FetchMedia(ctx, "$f1", nil)
		require.NoError(t, err)

		require.NoError(t, e.DeleteRequest(ctx, chat.ID))

		assert.NoFileExists(t, path)
	})
}

func TestHostileNameIsNotAPath(t *testing.T) {
	e, _, dir := withFile(t, serve("picture"))
	hostile := photo()
	hostile.Name = "../../x"
	addFile(t, e, onlyChat(t, e).ID, "$../../x", hostile)

	path, err := e.FetchMedia(ctx, "$../../x", nil)

	require.NoError(t, err)
	assert.Equal(t, filepath.Join(dir, "media"), filepath.Dir(path))
	assert.Equal(t, cachePath(dir, "$../../x"), path)
}

func TestFetchEvictsOverLimit(t *testing.T) {
	e, _, dir := withFile(t, serve("picture")) // 7 bytes each
	addFile(t, e, onlyChat(t, e).ID, "$f2", photo())
	e.mediaLimit = 10
	first, err := e.FetchMedia(ctx, "$f1", nil)
	require.NoError(t, err)
	_, err = e.st.SetMediaPath(ctx, "$f1", first, 0, 1)
	require.NoError(t, err)

	second, err := e.FetchMedia(ctx, "$f2", nil)

	require.NoError(t, err)
	assert.NoFileExists(t, first)
	assert.FileExists(t, second)
	assert.Empty(t, stored(t, e, "$f1").Path)

	// A file that alone is over the limit is not kept.
	e.mediaLimit = 3
	_, err = e.FetchMedia(ctx, "$f1", nil)
	require.Error(t, err)
	assert.Empty(t, cached(t, dir))
}

func TestDownloadOfAnotherLengthIsNotKept(t *testing.T) {
	for name, declared := range map[string]int64{"short": 10, "long": 2} {
		t.Run(name, func(t *testing.T) {
			e, fake, dir := withFile(t, func(context.Context) (mediaproxy.GetMediaResponse, error) {
				response := fileData("half")
				response.ContentLength = declared
				return response, nil
			})

			_, err := e.FetchMedia(ctx, "$f1", nil)

			require.Error(t, err)
			assert.Empty(t, cached(t, dir))
			assert.Empty(t, stored(t, e, "$f1").Path)
			assert.EqualValues(t, 1, fake.calls.Load(), "not retried on its own")
		})
	}
}

func TestDownloadOfUndeclaredLengthIsKept(t *testing.T) {
	e, _, _ := withFile(t, func(context.Context) (mediaproxy.GetMediaResponse, error) {
		response := fileData("picture")
		response.ContentLength = -1
		return response, nil
	})

	path, err := e.FetchMedia(ctx, "$f1", nil)

	require.NoError(t, err)
	assert.FileExists(t, path)
}

func TestEmptyDownloadIsNotKept(t *testing.T) {
	for name, length := range map[string]int64{"declared empty": 0, "undeclared": -1} {
		t.Run(name, func(t *testing.T) {
			e, fake, dir := withFile(t, func(context.Context) (mediaproxy.GetMediaResponse, error) {
				response := fileData("")
				response.ContentLength = length
				return response, nil
			})

			_, err := e.FetchMedia(ctx, "$f1", nil)

			require.Error(t, err)
			assert.Empty(t, cached(t, dir))
			assert.Empty(t, stored(t, e, "$f1").Path)
			assert.EqualValues(t, 1, fake.calls.Load(), "not retried on its own")
		})
	}
}

func TestEmptyFileFromCallbackIsNotKept(t *testing.T) {
	e, _, dir := withFile(t, func(context.Context) (mediaproxy.GetMediaResponse, error) {
		return &mediaproxy.GetMediaResponseFile{Callback: func(*os.File) (*mediaproxy.FileMeta, error) { return &mediaproxy.FileMeta{}, nil }}, nil
	})

	_, err := e.FetchMedia(ctx, "$f1", nil)

	require.Error(t, err)
	assert.Empty(t, cached(t, dir))
}

func TestTouchMediaIsAUseWithoutARequest(t *testing.T) {
	e, fake, _ := withFile(t, serve("picture"))
	path, err := e.FetchMedia(ctx, "$f1", nil)
	require.NoError(t, err)
	_, err = e.st.SetMediaPath(ctx, "$f1", path, 0, 1)
	require.NoError(t, err)

	require.NoError(t, e.TouchMedia(ctx, []string{"$f1"}))

	assert.EqualValues(t, 1, fake.calls.Load(), "touching asks the network for nothing")
	var usedMS int64
	require.NoError(t, e.db.QueryRow(ctx, "SELECT used_ms FROM um_media WHERE message_id = '$f1'").Scan(&usedMS))
	assert.Greater(t, usedMS, int64(1))
}
