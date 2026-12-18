package core

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"sync"
	"time"
)

const (
	pictureDir = "pictures"
	// pictureTTL is how long a fetched picture is kept before it is asked for
	// again, and how long a chat without one is left alone.
	pictureTTL = 7 * 24 * time.Hour
	// pictureRetry is how long a failed fetch is not tried again.
	pictureRetry = 10 * time.Minute
	// maxPictureBytes is the largest picture kept.
	maxPictureBytes = 8 << 20
)

// errNoInfo means the network answered nothing about the person, which says
// nothing about whether they have a picture.
var errNoInfo = errors.New("the network knows nothing more of this person")

// ErrPictureFailed means the picture could not be had a moment ago, and the
// network was not asked again.
var ErrPictureFailed = errors.New("the profile picture could not be fetched")

// ProfilePicture returns the path of the picture of the person in a one-to-one
// chat, or "" when there is none. The network is asked only here, which the app
// calls for a picture that is on screen, and once for each picture: the file
// stays in the media cache, and goes with it when that fills up.
func (e *Engine) ProfilePicture(ctx context.Context, chatID string) (string, error) {
	if path, ok, err := e.cachedPicture(ctx, chatID); err != nil || ok {
		return path, err
	}
	lock := e.pictureLock(chatID)
	lock.mu.Lock()
	defer e.pictureUnlock(chatID, lock)
	// Another caller may have fetched it while this one waited.
	if path, ok, err := e.cachedPicture(ctx, chatID); err != nil || ok {
		return path, err
	}
	if e.pictureRecentlyFailed(chatID) {
		return "", ErrPictureFailed
	}
	path, err := e.fetchPicture(ctx, chatID)
	if errors.Is(err, errNoInfo) {
		// Not remembered as "no picture": the network only did not say, and is asked again after the short wait.
		e.pictureFail(chatID)
		return "", nil
	}
	if err != nil {
		e.pictureFail(chatID)
		return "", fmt.Errorf("%w: %w", ErrPictureFailed, err)
	}
	return path, nil
}

// pictureLock returns the lock of one chat's picture and counts the caller as
// one who wants it; pictureUnlock gives it back and forgets the lock when no
// one wants it.
func (e *Engine) pictureLock(chatID string) *pictureLock {
	e.pictureMu.Lock()
	defer e.pictureMu.Unlock()
	if e.pictureLocks == nil {
		e.pictureLocks, e.pictureFailed = map[string]*pictureLock{}, map[string]time.Time{}
	}
	if e.pictureLocks[chatID] == nil {
		e.pictureLocks[chatID] = new(pictureLock)
	}
	e.pictureLocks[chatID].users++
	return e.pictureLocks[chatID]
}

func (e *Engine) pictureUnlock(chatID string, l *pictureLock) {
	l.mu.Unlock()
	e.pictureMu.Lock()
	defer e.pictureMu.Unlock()
	if l.users--; l.users == 0 {
		delete(e.pictureLocks, chatID)
	}
}

// pictureFail remembers that the picture could not be had now, and forgets the
// failures whose wait is over.
func (e *Engine) pictureFail(chatID string) {
	e.pictureMu.Lock()
	defer e.pictureMu.Unlock()
	now := e.now()
	for id, at := range e.pictureFailed {
		if now.Sub(at) >= pictureRetry {
			delete(e.pictureFailed, id)
		}
	}
	e.pictureFailed[chatID] = now
}

func (e *Engine) pictureRecentlyFailed(chatID string) bool {
	e.pictureMu.Lock()
	defer e.pictureMu.Unlock()
	at, ok := e.pictureFailed[chatID]
	return ok && e.now().Sub(at) < pictureRetry
}

// cachedPicture says whether the picture is known and fresh, and where it is.
func (e *Engine) cachedPicture(ctx context.Context, chatID string) (path string, ok bool, err error) {
	pic, found, err := e.st.Picture(ctx, chatID)
	if err != nil || !found || e.now().Sub(time.UnixMilli(pic.FetchedMS)) > pictureTTL {
		return "", false, err
	}
	if pic.Path == "" {
		return "", true, nil
	}
	if _, err := os.Stat(pic.Path); errors.Is(err, fs.ErrNotExist) {
		return "", false, nil
	}
	return pic.Path, true, e.st.TouchPicture(ctx, chatID, e.now().UnixMilli())
}

func (e *Engine) fetchPicture(ctx context.Context, chatID string) (string, error) {
	portal, err := e.portal(ctx, chatID)
	if err != nil {
		return "", err
	}
	// A group has no one person to show.
	if portal.OtherUserID == "" {
		return "", nil
	}
	login, err := defaultLogin(ctx, portal.Bridge)
	if err != nil {
		return "", err
	}
	ghost, err := portal.Bridge.GetGhostByID(ctx, portal.OtherUserID)
	if err != nil {
		return "", fmt.Errorf("find the person: %w", err)
	}
	info, err := login.Client.GetUserInfo(ctx, ghost)
	if err != nil {
		return "", err
	}
	if info == nil {
		return "", errNoInfo
	}
	if info.Avatar == nil || info.Avatar.Remove || info.Avatar.Get == nil {
		// Asked once: the network is not asked again for a week.
		return "", e.st.SetPicture(ctx, chatID, "", 0, e.now().UnixMilli())
	}
	data, err := info.Avatar.Get(ctx)
	if err != nil {
		return "", err
	}
	if len(data) == 0 || len(data) > maxPictureBytes {
		return "", e.st.SetPicture(ctx, chatID, "", 0, e.now().UnixMilli())
	}
	return e.keepPicture(ctx, chatID, data)
}

func (e *Engine) keepPicture(ctx context.Context, chatID string, data []byte) (string, error) {
	sum := sha256.Sum256([]byte(chatID))
	dir := filepath.Join(e.cfg.DataDir, mediaDir, pictureDir)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return "", fmt.Errorf("keep the picture: %w", errors.Unwrap(err))
	}
	path := filepath.Join(dir, hex.EncodeToString(sum[:]))
	e.mediaFiles.Lock()
	defer e.mediaFiles.Unlock()
	if err := os.WriteFile(path+tempSuffix, data, 0o600); err != nil {
		return "", fmt.Errorf("keep the picture: %w", errors.Unwrap(err))
	}
	if err := os.Rename(path+tempSuffix, path); err != nil {
		return "", fmt.Errorf("keep the picture: %w", errors.Unwrap(err))
	}
	if err := e.st.SetPicture(ctx, chatID, path, int64(len(data)), e.now().UnixMilli()); err != nil {
		e.removeFiles([]string{path})
		return "", err
	}
	evicted, err := e.st.EvictMedia(ctx, e.mediaLimit)
	if err != nil {
		e.log.Err(err).Msg("Failed to trim the media cache")
	}
	e.removeFiles(evicted)
	for _, gone := range evicted {
		if gone == path {
			return "", nil
		}
	}
	return path, nil
}

// pictureLock keeps the fetches of one chat's picture one at a time.
type pictureLock struct {
	mu    sync.Mutex
	users int // guarded by Engine.pictureMu
}
