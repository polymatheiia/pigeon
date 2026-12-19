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

	"maunium.net/go/mautrix/bridgev2"
)

const (
	pictureDir = "pictures"
	// pictureTTL is how long a fetched picture is kept before it is asked for
	// again, and how long a chat without one is left alone.
	pictureTTL = 7 * 24 * time.Hour
	// pictureRetry is how long a failed fetch is not tried again.
	pictureRetry = 10 * time.Minute
	// pictureBurst pictures may be fetched at once; after that one in each pictureGap.
	// A fast scroll over hundreds of chats must not be hundreds of requests to the network.
	pictureBurst = 5
	pictureGap   = 3 * time.Second
	// maxPictureBytes is the largest picture kept.
	maxPictureBytes = 8 << 20
)

// errNoInfo means the network answered nothing about the person, which says
// nothing about whether they have a picture.
var errNoInfo = errors.New("the network knows nothing more of this person")

// ErrPictureFailed means the picture could not be had a moment ago, and the
// network was not asked again.
var ErrPictureFailed = errors.New("the profile picture could not be fetched")

// ErrPictureRate is the part of ErrPictureFailed that is only the pace: the picture was not asked for, and may be asked again.
var ErrPictureRate = errors.New(CodePictureRate + ": asked too fast, try later")

// ProfilePicture returns the path of the picture of the person in a one-to-one
// chat, or "" when there is none. The network is asked only here, which the app
// calls for a picture that is on screen, and once for each picture: the file
// stays in the media cache, and goes with it when that fills up.
func (e *Engine) ProfilePicture(ctx context.Context, chatID string) (string, error) {
	if path, ok, err := e.cachedPicture(ctx, chatID); err != nil || ok {
		return path, err
	}
	lock := e.pictures.lock(chatID)
	lock.mu.Lock()
	defer e.pictures.unlock(chatID, lock)
	// Another caller may have fetched it while this one waited.
	if path, ok, err := e.cachedPicture(ctx, chatID); err != nil || ok {
		return path, err
	}
	// A stopped or still connecting engine, or a chat that is gone, is no failure of the picture: it takes no
	// token and is not remembered.
	portal, err := e.portal(ctx, chatID)
	if err != nil {
		return "", err
	}
	if e.pictures.recentlyFailed(chatID, e.now()) {
		return "", ErrPictureFailed
	}
	if !e.pictures.take(e.now()) {
		// Not remembered as a failure: the app asks again when the picture is on screen again.
		return "", fmt.Errorf("%w: %w", ErrPictureFailed, ErrPictureRate)
	}
	path, err := e.fetchPicture(ctx, portal, chatID)
	if errors.Is(err, errNoInfo) {
		// Not remembered as "no picture": the network only did not say, and is asked again after the short wait.
		e.pictures.fail(chatID, e.now())
		return "", nil
	}
	if err != nil {
		e.pictures.fail(chatID, e.now())
		return "", fmt.Errorf("%w: %w", ErrPictureFailed, err)
	}
	return path, nil
}

// pictureFetcher keeps the fetches of one chat's picture one at a time, and
// remembers which failed lately.
type pictureFetcher struct {
	mu     sync.Mutex // guards locks and failed
	locks  map[string]*pictureLock
	failed map[string]time.Time
	tokens float64   // guarded by mu: fetches left in the burst
	refill time.Time // guarded by mu: when tokens was last brought up to date
}

// take reserves one fetch, or says there is no room for one now.
func (p *pictureFetcher) take(now time.Time) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.refill.IsZero() {
		p.tokens = pictureBurst
	} else if now.After(p.refill) {
		p.tokens = min(pictureBurst, p.tokens+float64(now.Sub(p.refill))/float64(pictureGap))
	}
	p.refill = now
	if p.tokens < 1 {
		return false
	}
	p.tokens--
	return true
}

// lock returns the lock of one chat's picture and counts the caller as one who
// wants it; unlock gives it back and forgets the lock when no one wants it.
func (p *pictureFetcher) lock(chatID string) *pictureLock {
	p.mu.Lock()
	defer p.mu.Unlock()
	if p.locks == nil {
		p.locks, p.failed = map[string]*pictureLock{}, map[string]time.Time{}
	}
	if p.locks[chatID] == nil {
		p.locks[chatID] = new(pictureLock)
	}
	p.locks[chatID].users++
	return p.locks[chatID]
}

func (p *pictureFetcher) unlock(chatID string, l *pictureLock) {
	l.mu.Unlock()
	p.mu.Lock()
	defer p.mu.Unlock()
	if l.users--; l.users == 0 {
		delete(p.locks, chatID)
	}
}

// fail remembers that the picture could not be had at now, and forgets the
// failures whose wait is over.
func (p *pictureFetcher) fail(chatID string, now time.Time) {
	p.mu.Lock()
	defer p.mu.Unlock()
	for id, at := range p.failed {
		if now.Sub(at) >= pictureRetry {
			delete(p.failed, id)
		}
	}
	p.failed[chatID] = now
}

func (p *pictureFetcher) recentlyFailed(chatID string, now time.Time) bool {
	p.mu.Lock()
	defer p.mu.Unlock()
	at, ok := p.failed[chatID]
	return ok && now.Sub(at) < pictureRetry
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

func (e *Engine) fetchPicture(ctx context.Context, portal *bridgev2.Portal, chatID string) (string, error) {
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
		// A person the network already has a name for is not asked about: the picture it gave when it
		// first met them is the one kept.
		if mx := e.matrix(); mx != nil {
			if data, found, err := mx.Avatar(ctx, ghost.ID); err != nil {
				return "", err
			} else if found {
				return e.keepPicture(ctx, chatID, data)
			}
		}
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
		return "", fmt.Errorf("keep the picture: %w", withoutPath(err))
	}
	path := filepath.Join(dir, hex.EncodeToString(sum[:]))
	e.mediaFiles.Lock()
	defer e.mediaFiles.Unlock()
	if err := os.WriteFile(path+tempSuffix, data, 0o600); err != nil {
		return "", fmt.Errorf("keep the picture: %w", withoutPath(err))
	}
	if err := os.Rename(path+tempSuffix, path); err != nil {
		return "", fmt.Errorf("keep the picture: %w", withoutPath(err))
	}
	if err := e.st.SetPicture(ctx, chatID, path, int64(len(data)), e.now().UnixMilli()); err != nil {
		e.removeFiles([]string{path})
		return "", err
	}
	evicted := e.evictMedia(ctx)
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
	users int // guarded by pictureFetcher.mu
}
