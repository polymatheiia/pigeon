package core

import (
	"cmp"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync/atomic"
	"time"
	"unicode"

	"go.mau.fi/util/exmime"
	"maunium.net/go/mautrix"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/mediaproxy"

	"unifiedmessenger/engine/localmatrix"
	"unifiedmessenger/engine/store"
)

const (
	// maxCacheBytes is the most that cached files take together.
	maxCacheBytes = 1 << 30
	// maxFileBytes is the largest file the network accepts to download.
	maxFileBytes = 100_000_000
	mediaDir     = "media"
	tempSuffix   = ".tmp"
)

// ErrMediaGone means a message's file cannot be had any more.
var ErrMediaGone = errors.New("media is no longer available")

// ErrTooLarge means a file is over what the chat takes.
var ErrTooLarge = errors.New("file is too large")

var errEmptyFile = errors.New("the file is empty")

var errUnknownKind = errors.New("unknown kind of file")

// extensions are for types that can be sent and that Go's own table, the only
// one on a phone, lacks or names oddly.
var extensions = map[string]string{"video/quicktime": ".mov", "video/ogg": ".ogv", "audio/wav": ".wav"}

var errClosed = errors.New("the engine is closed")

// fetchError keeps the library's text to itself: it can hold the file's address,
// and that can hold its name.
type fetchError struct{ err error }

func (fetchError) Error() string   { return "could not fetch the file" }
func (f fetchError) Unwrap() error { return f.err }

// mediaFetch is the one download of a message's file that is in flight.
type mediaFetch struct {
	ctx     context.Context // done once the download is cancelled
	cancel  context.CancelCauseFunc
	waiters map[chan struct{}]bool // one per caller, signalled on progress

	received, total atomic.Int64

	done chan struct{} // closed once path and err are set
	path string
	err  error
}

// sendKinds are the kinds of file that can be sent: the message type of each,
// and the name under which a chat says what it takes of it.
var sendKinds = map[string]struct{ message, capability event.MessageType }{
	"photo": {event.MsgImage, event.MsgImage},
	"video": {event.MsgVideo, event.MsgVideo},
	"audio": {event.MsgAudio, event.MsgAudio},
	"voice": {event.MsgAudio, event.CapMsgVoice},
	"file":  {event.MsgFile, event.MsgFile},
}

// SendFile sends a file once, like Send. kind is photo, video, voice, audio or
// file. info holds what the caller knows of the picture or recording. It sends a
// copy of its own, so the source may go once this returns.
func (e *Engine) SendFile(ctx context.Context, chatID, sourcePath, kind, mime, name string, info store.MediaInfo) (string, error) {
	if _, known := sendKinds[kind]; !known {
		return "", errUnknownKind
	}
	mime = headerSafe(mime)
	portal, err := e.sendable(ctx, chatID)
	if err != nil {
		return "", err
	}
	login, err := defaultLogin(ctx, portal.Bridge)
	if err != nil {
		return "", err
	}
	kind, limit, err := fileKind(login.Client.GetCapabilities(ctx, portal), kind, mime)
	if err != nil {
		return "", err
	}
	messageID := newMessageID()
	path := e.mediaPath(messageID)
	size, err := copyFile(sourcePath, path, limit)
	if err != nil {
		return "", err
	}
	name = sentName(name, kind, mime)
	m := outgoing(messageID, chatID, name)
	m.Media = &store.Media{Kind: kind, Name: name, MIME: mime, Size: size, Path: path, MediaInfo: info}
	// The copy took time, in which a warning may have come.
	if portal, err = e.sendable(ctx, chatID); err == nil {
		err = e.send(ctx, portal, m)
	}
	if err != nil {
		e.removeFiles([]string{path})
		return "", err
	}
	return messageID, nil
}

// fileKind returns the kind a file is sent as in a chat that takes these, and the
// largest size it may have: the chat's, but never over what the engine copies.
// A type the chat does not take as its kind is sent as a file.
func fileKind(features *event.RoomFeatures, kind, mime string) (string, int64, error) {
	feature := features.File[sendKinds[kind].capability]
	if feature == nil || feature.GetMimeSupport(mime).Reject() {
		kind, feature = "file", features.File[event.MsgFile]
	}
	if feature == nil {
		return "", 0, errors.New("this chat takes no files")
	}
	// A network may take more than the engine will copy and hold.
	return kind, min(feature.MaxSize, maxFileBytes), nil
}

// sentName is the name a file is sent under. It comes from whichever app shared
// the file.
func sentName(name, kind, mime string) string {
	if name = strings.TrimSpace(headerSafe(name)); name != "" {
		return name
	}
	return kind + cmp.Or(extensions[exmime.Trim(mime)], exmime.ExtensionFromMimetype(mime), ".bin")
}

// headerSafe drops what could end a header line or a quoted value in it. The
// library writes a file's name and type into its upload as they are.
func headerSafe(value string) string {
	return strings.Map(func(r rune) rune {
		if unicode.IsControl(r) || strings.ContainsRune(`"'\`, r) {
			return -1
		}
		return r
	}, value)
}

// content is what the bridge gets for one of our messages.
func content(m store.Message) event.Content {
	message := &event.MessageEventContent{MsgType: event.MsgText, Body: m.Body}
	c := event.Content{Parsed: message}
	if m.Media == nil {
		return c
	}
	message.MsgType = sendKinds[m.Media.Kind].message
	// The same name in both means there is no caption.
	message.FileName, message.Body = m.Media.Name, m.Media.Name
	message.URL = localmatrix.OutgoingURI(filepath.Base(m.Media.Path))
	message.Info = &event.FileInfo{MimeType: m.Media.MIME, Size: int(m.Media.Size)}
	switch m.Media.Kind {
	case "photo":
		message.Info.Width, message.Info.Height = m.Media.Width, m.Media.Height
	case "video":
		message.Info.Width, message.Info.Height = m.Media.Width, m.Media.Height
		message.Info.Duration = int(m.Media.DurationMS)
	case "voice", "audio":
		// The library takes the duration from here before anywhere else.
		message.Info.Duration = int(m.Media.DurationMS)
	}
	if m.Media.Kind == "voice" {
		message.MSC3245Voice = &event.MSC3245Voice{}
		// In encrypted chats mautrix-meta looks for the mark here.
		c.Raw = map[string]any{"org.matrix.msc3245.voice": map[string]any{}}
	}
	return c
}

// copyFile copies source to path through a temporary file, if it has at least one
// byte and at most limit. The errors name no file.
func copyFile(source, path string, limit int64) (int64, error) {
	// Before opening: opening a pipe waits for a writer.
	info, err := os.Stat(source)
	switch {
	case err != nil:
		return 0, fmt.Errorf("read the file: %w", errors.Unwrap(err))
	case !info.Mode().IsRegular():
		return 0, errors.New("not a file")
	case info.Size() > limit:
		return 0, ErrTooLarge
	}
	in, err := os.Open(source)
	if err != nil {
		return 0, fmt.Errorf("read the file: %w", errors.Unwrap(err))
	}
	defer in.Close()
	dir := filepath.Dir(path)
	if err = os.MkdirAll(dir, 0o700); err != nil {
		return 0, fmt.Errorf("create the media directory: %w", err)
	}
	out, err := os.CreateTemp(dir, "*"+tempSuffix) // mode 0600
	if err != nil {
		return 0, fmt.Errorf("create a file: %w", err)
	}
	// After the rename there is nothing left to remove.
	defer os.Remove(out.Name())
	defer out.Close()
	// One byte over the limit shows a file that grew since it was measured.
	size, err := io.Copy(out, io.LimitReader(in, limit+1))
	var pathErr *fs.PathError
	switch {
	case errors.As(err, &pathErr):
		return 0, fmt.Errorf("copy the file: %w", pathErr.Err)
	case err != nil:
		return 0, fmt.Errorf("copy the file: %w", err)
	case size > limit:
		return 0, ErrTooLarge
	case size == 0:
		return 0, errEmptyFile
	}
	if err = out.Sync(); err != nil {
		return 0, fmt.Errorf("write the file: %w", err)
	}
	if err = os.Rename(out.Name(), path); err != nil {
		return 0, fmt.Errorf("keep the file: %w", err)
	}
	return size, nil
}

// mediaPath is where a message's file is kept. It is not the file's own name,
// which the sender chose.
func (e *Engine) mediaPath(messageID string) string {
	sum := sha256.Sum256([]byte(messageID))
	return filepath.Join(e.cfg.DataDir, mediaDir, hex.EncodeToString(sum[:]))
}

// FetchMedia returns the path of a message's file, asking the network for it
// unless it is cached. progress, if not nil, is called on the caller's goroutine;
// total is 0 while the size is unknown.
//
// Callers for one message share one download. A caller whose ctx ends leaves it
// to the others, and the last one to leave cancels it. CancelMedia, a halt and
// Close cancel it for all of them. A failed download is not tried again until the
// next call.
func (e *Engine) FetchMedia(ctx context.Context, messageID string, progress func(done, total int64)) (string, error) {
	for {
		media, err := e.cachedMedia(ctx, messageID)
		if err != nil || media.Path != "" {
			return media.Path, err
		}
		f, progressed, err := e.joinFetch(messageID, media)
		if err != nil {
			return "", err
		}
		if progressed == nil {
			// A cancelled download is still ending. Start a new one after it.
			select {
			case <-f.done:
				continue
			case <-ctx.Done():
				return "", ctx.Err()
			}
		}
		report := func() {
			if progress != nil {
				progress(f.received.Load(), f.total.Load())
			}
		}
		for {
			select {
			case <-progressed:
				report()
			case <-f.done:
				if f.err == nil {
					report()
				}
				return f.path, f.err
			case <-ctx.Done():
				e.leaveFetch(f, progressed)
				return "", ctx.Err()
			}
		}
	}
}

// CancelMedia stops the download of a message's file, for every caller.
func (e *Engine) CancelMedia(messageID string) {
	e.mediaMu.Lock()
	defer e.mediaMu.Unlock()
	if f := e.fetches[messageID]; f != nil {
		f.cancel(context.Canceled)
	}
}

// TouchMedia records that the cached files of these messages were just viewed
// or played. It is local: no request is made and no file is read.
func (e *Engine) TouchMedia(ctx context.Context, messageIDs []string) error {
	e.mediaFiles.Lock()
	defer e.mediaFiles.Unlock()
	return e.st.TouchMedia(ctx, messageIDs, time.Now().UnixMilli())
}

// cachedMedia returns the message's file record. Its Path is set only if the
// file is there, and asking counts as a use of it.
func (e *Engine) cachedMedia(ctx context.Context, messageID string) (store.Media, error) {
	e.mediaFiles.Lock()
	defer e.mediaFiles.Unlock()
	media, found, err := e.st.Media(ctx, messageID)
	if err != nil {
		return store.Media{}, fmt.Errorf("read the file record: %w", err)
	} else if !found {
		return store.Media{}, ErrMediaGone
	} else if media.Path == "" {
		return media, nil
	}
	var size, usedMS int64
	info, err := os.Stat(media.Path)
	switch {
	case errors.Is(err, fs.ErrNotExist):
		media.Path = "" // forgotten below
	case err != nil:
		return store.Media{}, fmt.Errorf("find the cached file: %w", errors.Unwrap(err))
	default:
		size, usedMS = info.Size(), time.Now().UnixMilli()
	}
	found, err = e.st.SetMediaPath(ctx, messageID, media.Path, size, usedMS)
	if err != nil {
		return store.Media{}, fmt.Errorf("record the use of a file: %w", err)
	} else if !found {
		return store.Media{}, ErrMediaGone
	}
	return media, nil
}

// joinFetch adds a caller to the download of a message's file, starting it if
// there is none. A nil channel means the one there is was cancelled.
func (e *Engine) joinFetch(messageID string, media store.Media) (*mediaFetch, chan struct{}, error) {
	e.mediaMu.Lock()
	defer e.mediaMu.Unlock()
	f := e.fetches[messageID]
	if f != nil && f.ctx.Err() != nil {
		return f, nil, nil
	}
	if f == nil {
		switch {
		case e.mediaClosed:
			return nil, nil, errClosed
		case len(media.Ref) == 0:
			return nil, nil, ErrMediaGone
		}
		// Checked under mediaMu: a halt after this cancels the download.
		if _, err := e.connected(); err != nil {
			return nil, nil, err
		} else if e.download == nil {
			return nil, nil, errors.New("the network cannot download files")
		}
		ctx, cancel := context.WithCancelCause(e.log.WithContext(context.Background()))
		f = &mediaFetch{ctx: ctx, cancel: cancel, waiters: map[chan struct{}]bool{}, done: make(chan struct{})}
		e.fetches[messageID] = f
		go e.runFetch(messageID, f)
	}
	progressed := make(chan struct{}, 1)
	f.waiters[progressed] = true
	return f, progressed, nil
}

// leaveFetch drops a caller. With none left, nothing wants the file.
func (e *Engine) leaveFetch(f *mediaFetch, progressed chan struct{}) {
	e.mediaMu.Lock()
	defer e.mediaMu.Unlock()
	delete(f.waiters, progressed)
	if len(f.waiters) == 0 {
		f.cancel(context.Canceled)
	}
}

// cancelFetches cancels every download and returns the channels that close when
// they have ended.
func (e *Engine) cancelFetches(cause error) []<-chan struct{} {
	e.mediaMu.Lock()
	defer e.mediaMu.Unlock()
	var ending []<-chan struct{}
	for _, f := range e.fetches {
		f.cancel(cause)
		ending = append(ending, f.done)
	}
	return ending
}

func (e *Engine) stopFetches() {
	for _, done := range e.cancelFetches(context.Canceled) {
		<-done
	}
}

// closeFetches stops every download for good.
func (e *Engine) closeFetches() {
	e.mediaMu.Lock()
	e.mediaClosed = true
	e.mediaMu.Unlock()
	e.stopFetches()
}

func (e *Engine) runFetch(messageID string, f *mediaFetch) {
	f.path, f.err = e.fetch(messageID, f)
	e.mediaMu.Lock()
	delete(e.fetches, messageID)
	e.mediaMu.Unlock()
	f.cancel(nil) // releases the context
	close(f.done)
}

func (e *Engine) fetch(messageID string, f *mediaFetch) (path string, err error) {
	// Whatever failed in a cancelled download failed because of that.
	defer func() {
		if cause := context.Cause(f.ctx); err != nil && cause != nil {
			err = cause
		}
	}()
	// The download before this one may have just stored the file.
	media, err := e.cachedMedia(f.ctx, messageID)
	if err != nil || media.Path != "" {
		return media.Path, err
	}
	dir := filepath.Join(e.cfg.DataDir, mediaDir)
	if err = os.MkdirAll(dir, 0o700); err != nil {
		return "", fmt.Errorf("create the media directory: %w", err)
	}
	file, err := os.CreateTemp(dir, "*"+tempSuffix) // mode 0600
	if err != nil {
		return "", fmt.Errorf("create a file: %w", err)
	}
	// After the rename there is nothing left to remove.
	defer os.Remove(file.Name())
	defer file.Close()
	if err = e.downloadTo(f, media, file); err != nil {
		return "", err
	}
	if err = file.Sync(); err != nil {
		return "", fmt.Errorf("write the file: %w", err)
	}
	info, err := file.Stat()
	if err != nil {
		return "", fmt.Errorf("measure the file: %w", err)
	}
	if f.ctx.Err() != nil {
		return "", context.Cause(f.ctx)
	}
	if info.Size() == 0 {
		return "", fetchError{io.ErrUnexpectedEOF}
	}
	f.received.Store(info.Size())
	f.total.Store(info.Size())
	return e.keepFile(context.WithoutCancel(f.ctx), messageID, file.Name(), info.Size())
}

// downloadTo writes the message's file from the network into file.
func (e *Engine) downloadTo(f *mediaFetch, media store.Media, file *os.File) error {
	response, err := e.download(f.ctx, media.Ref, nil)
	if err == nil {
		switch response := response.(type) {
		case *mediaproxy.GetMediaResponseData:
			defer response.Reader.Close()
			total := response.ContentLength
			if total <= 0 {
				total = media.Size
			}
			f.total.Store(total)
			var copied int64
			copied, err = io.Copy(&progressWriter{e: e, f: f, out: file}, response.Reader)
			// A stream can end early without an error.
			if err == nil && response.ContentLength > 0 && copied != response.ContentLength {
				err = io.ErrUnexpectedEOF
			}
			// With no length to compare, an empty body is still no file.
			if err == nil && copied == 0 {
				err = io.ErrUnexpectedEOF
			}
		case *mediaproxy.GetMediaResponseFile:
			_, err = response.Callback(file)
		default:
			err = fmt.Errorf("unsupported media response %T", response)
		}
	}
	switch {
	case err == nil:
		return nil
	case errors.Is(err, mautrix.MNotFound), errors.Is(err, bridgev2.ErrDirectMediaMessageNotFound), reloadNeeded(err):
		return ErrMediaGone
	}
	e.haltIfAccountError(err)
	return fetchError{err}
}

// reloadNeeded is WhatsApp's answer for a file that its servers no longer have
// and that only the phone could send again, which this app never asks for.
func reloadNeeded(err error) bool {
	var resp mautrix.RespError
	return errors.As(err, &resp) && resp.ErrCode == "COM.BEEPER.MEDIA_RELOAD_NEEDED"
}

// keepFile moves a downloaded file into the cache and trims the cache.
func (e *Engine) keepFile(ctx context.Context, messageID, temp string, size int64) (string, error) {
	path := e.mediaPath(messageID)
	e.mediaFiles.Lock()
	defer e.mediaFiles.Unlock()
	if err := os.Rename(temp, path); err != nil {
		return "", fmt.Errorf("keep the file: %w", err)
	}
	found, err := e.st.SetMediaPath(ctx, messageID, path, size, time.Now().UnixMilli())
	if err != nil {
		e.removeFiles([]string{path})
		return "", fmt.Errorf("record the file: %w", err)
	} else if !found {
		// Removed while it was downloading.
		e.removeFiles([]string{path})
		return "", ErrMediaGone
	}
	evicted, err := e.st.EvictMedia(ctx, e.mediaLimit)
	if err != nil {
		e.log.Err(err).Msg("Failed to trim the media cache")
	}
	e.removeFiles(evicted)
	if slices.Contains(evicted, path) {
		return "", errors.New("no room for the file")
	}
	return path, nil
}

func (e *Engine) removeFiles(paths []string) {
	if err := store.RemoveFiles(paths); err != nil {
		e.log.Err(err).Msg("Failed to remove cached files")
	}
}

// sweepMedia removes the files in the media directory that no message has:
// unfinished downloads and copies, and what a crash left between a file and its
// record. Subdirectories are left alone. Nothing may be downloading or being
// copied.
func sweepMedia(ctx context.Context, st *store.Store, dataDir string) error {
	paths, err := st.MediaPaths(ctx)
	if err != nil {
		return fmt.Errorf("list the files of messages: %w", err)
	}
	// By name: the directory may be spelled differently than when it was stored.
	kept := make(map[string]bool, len(paths))
	for _, path := range paths {
		kept[filepath.Base(path)] = true
	}
	dir := filepath.Join(dataDir, mediaDir)
	entries, err := os.ReadDir(dir)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	} else if err != nil {
		return err
	}
	var unused []string
	for _, entry := range entries {
		if entry.Type().IsRegular() && !kept[entry.Name()] {
			unused = append(unused, filepath.Join(dir, entry.Name()))
		}
	}
	return store.RemoveFiles(unused)
}

// progressWriter counts what is written and tells the callers.
type progressWriter struct {
	e   *Engine
	f   *mediaFetch
	out io.Writer
}

func (w *progressWriter) Write(p []byte) (int, error) {
	if err := w.f.ctx.Err(); err != nil {
		return 0, err
	}
	n, err := w.out.Write(p)
	w.f.received.Add(int64(n))
	w.e.mediaMu.Lock()
	defer w.e.mediaMu.Unlock()
	for progressed := range w.f.waiters {
		select {
		case progressed <- struct{}{}:
		default:
		}
	}
	return n, err
}
