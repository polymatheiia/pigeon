package core

import (
	"cmp"
	"context"
	"errors"
	"fmt"
	"io/fs"
	"os"
	"path/filepath"
	"strings"
	"sync"

	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"
	"go.mau.fi/whatsmeow"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/status"

	"unifiedmessenger/engine/localmatrix"
)

const (
	haltFile           = "halted"
	resumeConfirmation = "I checked the account"
)

// ErrHalted means the engine stopped because of an account warning. Stored
// chats stay readable; Resume starts it again.
var ErrHalted = errors.New("stopped after an account warning")

// accountErrors are the errors after which nothing more may be sent to Meta.
var accountErrors = []struct {
	err  error
	code string
}{
	{httpclient.ErrCheckpointRequired, "checkpoint"},
	{httpclient.ErrChallengeRequired, "challenge"},
	{httpclient.ErrConsentRequired, "consent"},
	{httpclient.ErrAccountSuspended, "suspended"},
	{httpclient.ErrTokenInvalidated, "logged-out"},
	{httpclient.ErrRateLimited, "rate-limited"},
	{whatsmeow.ErrIQRateOverLimit, "rate-limited"},
}

// Halted reports whether the engine stopped, and why.
func (e *Engine) Halted() (bool, string) {
	e.mu.Lock()
	defer e.mu.Unlock()
	return e.haltCode != "", e.haltCode
}

// bridge is the way to everything that can reach the network.
func (e *Engine) bridge() (*bridgev2.Bridge, error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if e.haltCode != "" {
		return nil, ErrHalted
	}
	return e.br, nil
}

func (e *Engine) haltIfAccountError(err error) {
	for _, account := range accountErrors {
		if errors.Is(err, account.err) {
			e.halt(account.code)
			return
		}
	}
}

// haltIfAccountLog is for the errors that are only logged.
func (e *Engine) haltIfAccountLog(text string) {
	for _, account := range accountErrors {
		if strings.Contains(text, account.err.Error()) {
			e.halt(account.code)
			return
		}
	}
}

// onEvent passes events on to the app and stops on a broken login.
func (e *Engine) onEvent(evt localmatrix.Event) {
	e.sink(evt)
	if evt.Type == "state" && (evt.Status == string(status.StateBadCredentials) || evt.Status == string(status.StateUnknownError)) {
		e.halt(cmp.Or(evt.Detail, evt.Status))
	}
}

// halt records the reason on disk before anything else, so that a restart stays
// stopped. The bridge is stopped in the background: this is called from inside
// its callbacks.
func (e *Engine) halt(code string) {
	e.mu.Lock()
	if e.haltCode != "" {
		e.mu.Unlock()
		return
	}
	writeErr := writeHalt(e.cfg.DataDir, code)
	e.haltCode = code
	stop := e.stopBridge
	e.mu.Unlock()
	if writeErr != nil {
		e.log.Err(writeErr).Msg("Failed to record the halt")
	}
	e.log.Warn().Str("code", code).Msg("Halting")
	e.sink(localmatrix.Event{Type: "state", Status: "halted", Detail: code})
	go stop()
}

// Resume starts a halted engine again, after the owner has looked at the
// account.
func (e *Engine) Resume(confirm string) error {
	if confirm != resumeConfirmation {
		return fmt.Errorf("resume needs the confirmation %q", resumeConfirmation)
	}
	e.mu.Lock()
	code, stop := e.haltCode, e.stopBridge
	e.mu.Unlock()
	if code == "" {
		return nil
	}
	stop()
	ctx := context.Background()
	br, err := e.newBridge(ctx)
	if err != nil {
		return err
	}
	if err = os.Remove(filepath.Join(e.cfg.DataDir, haltFile)); err != nil && !errors.Is(err, fs.ErrNotExist) {
		return fmt.Errorf("remove halt record: %w", err)
	}
	e.mu.Lock()
	e.br, e.haltCode = br, ""
	e.mu.Unlock()
	return e.start(ctx)
}

// start runs the current bridge. A halt that happens meanwhile stops it only
// after it has finished starting, so nothing connects after the stop.
func (e *Engine) start(ctx context.Context) error {
	e.starting.Lock()
	defer e.starting.Unlock()
	e.mu.Lock()
	br := e.br
	e.stopBridge = sync.OnceFunc(func() {
		e.starting.Lock()
		defer e.starting.Unlock()
		br.Stop()
	})
	e.mu.Unlock()
	if err := br.Start(ctx); err != nil {
		return fmt.Errorf("start bridge: %w", err)
	}
	return nil
}

func readHalt(dataDir string) (string, error) {
	data, err := os.ReadFile(filepath.Join(dataDir, haltFile))
	if errors.Is(err, fs.ErrNotExist) {
		return "", nil
	} else if err != nil {
		return "", fmt.Errorf("read halt record: %w", err)
	}
	// Even an empty record means halted.
	return cmp.Or(string(data), "unknown"), nil
}

func writeHalt(dataDir, code string) (err error) {
	file, err := os.OpenFile(filepath.Join(dataDir, haltFile), os.O_WRONLY|os.O_CREATE|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	_, err = file.WriteString(code)
	err = errors.Join(err, file.Sync(), file.Close())
	dir, dirErr := os.Open(dataDir)
	if dirErr != nil {
		return errors.Join(err, dirErr)
	}
	return errors.Join(err, dir.Sync(), dir.Close())
}
