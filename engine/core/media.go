package core

import (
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
	"sync/atomic"

	"maunium.net/go/mautrix"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/mediaproxy"

	"pigeon/engine/sealed"
	"pigeon/engine/store"
)

const (
	// maxCacheBytes is the most that cached files take together.
	maxCacheBytes = 1 << 30
	// maxFileBytes is the largest file the network accepts to download.
	maxFileBytes = 100_000_000
	mediaDir     = "media"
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

// mediaPath is where a message's file is kept. It is not the file's own name,
// which the sender chose.
func (e *Engine) mediaPath(messageID string) string {
	sum := sha256.Sum256([]byte(messageID))
	return filepath.Join(e.cfg.DataDir, mediaDir, hex.EncodeToString(sum[:])+sealed.Suffix)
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
	return e.st.TouchMedia(ctx, messageIDs, e.now().UnixMilli())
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
	size, err = sealed.Size(media.Path)
	switch {
	case errors.Is(err, fs.ErrNotExist), errors.Is(err, sealed.ErrDamaged):
		media.Path = "" // forgotten below
	case err != nil:
		return store.Media{}, fmt.Errorf("find the cached file: %w", withoutPath(err))
	default:
		usedMS = e.now().UnixMilli()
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
	path = e.mediaPath(messageID)
	file, err := e.st.Files().Create(path)
	if err != nil {
		return "", fmt.Errorf("create a file: %w", withoutPath(err))
	}
	// Leaves nothing unless keepFile commits it.
	defer file.Close()
	if err = e.downloadTo(f, media, file); err != nil {
		return "", err
	}
	if f.ctx.Err() != nil {
		return "", context.Cause(f.ctx)
	}
	if file.Size() == 0 {
		return "", fetchError{io.ErrUnexpectedEOF}
	}
	f.received.Store(file.Size())
	f.total.Store(file.Size())
	return e.keepFile(context.WithoutCancel(f.ctx), messageID, path, file)
}

// downloadTo writes the message's file from the network into out.
func (e *Engine) downloadTo(f *mediaFetch, media store.Media, out io.Writer) error {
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
			copied, err = io.Copy(&progressWriter{e: e, f: f, out: out}, response.Reader)
			// A stream can end early without an error.
			if err == nil && response.ContentLength > 0 && copied != response.ContentLength {
				err = io.ErrUnexpectedEOF
			}
			// With no length to compare, an empty body is still no file.
			if err == nil && copied == 0 {
				err = io.ErrUnexpectedEOF
			}
		case *mediaproxy.GetMediaResponseFile:
			err = e.viaScratch(out, media.Size, func(scratch *os.File) error {
				_, err := response.Callback(scratch)
				return err
			})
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

// viaScratch gives write a real file with no name, which some libraries need to
// decrypt in, and copies what it wrote to out. size is what is expected.
func (e *Engine) viaScratch(out io.Writer, size int64, write func(*os.File) error) error {
	scratch, err := sealed.Scratch(filepath.Join(e.cfg.DataDir, mediaDir), size)
	if err != nil {
		return err
	}
	defer scratch.Close()
	if err = write(scratch); err != nil {
		return err
	}
	if _, err = scratch.Seek(0, io.SeekStart); err != nil {
		return err
	}
	_, err = io.Copy(out, scratch)
	return err
}

// reloadNeeded is WhatsApp's answer for a file that its servers no longer have
// and that only the phone could send again, which this app never asks for.
func reloadNeeded(err error) bool {
	var resp mautrix.RespError
	return errors.As(err, &resp) && resp.ErrCode == "COM.BEEPER.MEDIA_RELOAD_NEEDED"
}

// keepFile puts a downloaded file in the cache and trims the cache.
func (e *Engine) keepFile(ctx context.Context, messageID, path string, file *sealed.Writer) (string, error) {
	e.mediaFiles.Lock()
	defer e.mediaFiles.Unlock()
	if err := file.Commit(); err != nil {
		return "", fmt.Errorf("keep the file: %w", withoutPath(err))
	}
	found, err := e.st.SetMediaPath(ctx, messageID, path, file.Size(), e.now().UnixMilli())
	if err != nil {
		e.removeFiles([]string{path})
		return "", fmt.Errorf("record the file: %w", err)
	} else if !found {
		// Removed while it was downloading.
		e.removeFiles([]string{path})
		return "", ErrMediaGone
	}
	evicted := e.evictMedia(ctx)
	if slices.Contains(evicted, path) {
		return "", errors.New("no room for the file")
	}
	return path, nil
}

// evictMedia trims the media cache to its limit and removes the files it let go.
// It says once when the cache stays over the limit because what is left cannot
// be evicted, and again after it was back under.
func (e *Engine) evictMedia(ctx context.Context) []string {
	evicted, err := e.st.EvictMedia(ctx, e.mediaLimit)
	if err != nil {
		e.log.Err(err).Msg("Failed to trim the media cache")
	}
	e.removeFiles(evicted)
	if over := e.st.CacheOverLimit(); over > 0 && e.overLogged.CompareAndSwap(false, true) {
		e.log.Warn().Int64("over_bytes", over).Msg("The media cache is over its limit and holds nothing that can be evicted")
	} else if over == 0 {
		e.overLogged.Store(false)
	}
	return evicted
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

// fileBox is what the engine's files are sealed in.
func fileBox(cfg Config) (*sealed.Box, error) {
	key := cfg.FileKey
	if key == nil {
		var err error
		if key, err = sealed.KeyFrom(cfg.Key); err != nil {
			return nil, err
		}
	}
	return sealed.New(key)
}

// Files opens and seals the files the engine keeps.
func (e *Engine) Files() *sealed.Box { return e.st.Files() }

// sealMedia seals the files that an earlier version kept in the open. It goes
// one file at a time and removes the plain one only when the sealed one is
// recorded, so a stop in between loses nothing. Nothing may read a file meanwhile.
func sealMedia(ctx context.Context, st *store.Store, dataDir string) error {
	paths, err := st.PlainPaths(ctx)
	if err != nil {
		return fmt.Errorf("list the plain files: %w", err)
	}
	var failed error
	for _, path := range paths {
		to, err := st.Files().Seal(path)
		if errors.Is(err, fs.ErrNotExist) {
			continue // asked for again, it is fetched again
		}
		if err == nil {
			err = st.MoveFile(ctx, path, to)
		}
		if err == nil {
			err = store.RemoveFiles([]string{path})
		}
		failed = errors.Join(failed, withoutPath(err))
	}
	if failed != nil {
		return failed
	}
	// Whatever is still plain among the pictures belongs to nobody.
	dir := filepath.Join(dataDir, mediaDir, pictureDir)
	entries, err := os.ReadDir(dir)
	if errors.Is(err, fs.ErrNotExist) {
		return nil
	} else if err != nil {
		return withoutPath(err)
	}
	var unused []string
	for _, entry := range entries {
		if entry.Type().IsRegular() && !sealed.Is(entry.Name()) {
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
