package core

import (
	"context"
	"errors"
	"fmt"
	"time"

	"github.com/rs/zerolog"
	"go.mau.fi/mautrix-meta/pkg/metaid"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
)

const historyTimeout = time.Minute

// historyNetwork is a network whose older messages are handed over once, some
// time after the login.
type historyNetwork interface {
	HistoryPending() bool
}

// ErrHistoryPending means the older messages are not here yet: ask again later.
var ErrHistoryPending = errors.New("the older messages are still coming from your phone: try again later")

// LoadOlder asks the network for one page of messages older than the stored
// ones. atStart means there is nothing older, and nothing was asked. Requests
// run one at a time and are paced across all chats.
func (e *Engine) LoadOlder(ctx context.Context, chatID string) (atStart bool, err error) {
	portal, err := e.portal(ctx, chatID)
	if err != nil {
		return false, err
	}
	// The network would answer that there is nothing, and the bridge would keep
	// that answer for good.
	if network, ok := e.cfg.Network.(historyNetwork); ok && network.HistoryPending() {
		return false, ErrHistoryPending
	}
	br := portal.Bridge
	login, err := defaultLogin(ctx, br)
	if err != nil {
		return false, err
	}
	select {
	case e.historySlot <- struct{}{}:
		defer func() { <-e.historySlot }()
	case <-ctx.Done():
		return false, ctx.Err()
	}
	if atStart, err = historyOver(ctx, portal); atStart || err != nil {
		return atStart, err
	}
	select {
	case <-time.After(time.Until(e.historyDone.Add(e.historyDelay))):
	case <-ctx.Done():
		return false, ctx.Err()
	}
	// The request before this one may have brought a warning.
	if _, err = e.bridge(); err != nil {
		return false, err
	}
	defer func() { e.historyDone = time.Now() }()
	ctx, cancel := context.WithTimeout(ctx, historyTimeout)
	defer cancel()
	done := make(chan error, 1)
	finish := func(err error) {
		select {
		case done <- err:
		default:
		}
	}
	br.WakeupBackfillQueue(&bridgev2.ManualBackfill{
		Source: login,
		Portal: portal,
		// An abandoned request must not fetch later.
		RequestCtx:   ctx,
		DoneCallback: finish,
		// Despite its name, this hook is where the task has to be prepared: the
		// queue runs it in its own goroutine just before the task, so no queue
		// pass that already holds the row can overwrite the preparation.
		LogContext: func(c zerolog.Context) zerolog.Context {
			if err := e.armHistoryTask(ctx, portal, login); err != nil {
				finish(err)
			}
			return c
		},
	})
	select {
	case err = <-done:
		if err != nil {
			e.haltIfAccountError(err)
			return false, fmt.Errorf("load history: %w", err)
		}
		return false, nil
	case <-ctx.Done():
		return false, fmt.Errorf("load history: %w", ctx.Err())
	}
}

// NothingOlder says from what is stored, without asking the network, that
// LoadOlder has nothing to bring. False means there may be something.
func (e *Engine) NothingOlder(ctx context.Context, chatID string) (bool, error) {
	portal, err := e.portal(ctx, chatID)
	if err != nil {
		return false, err
	}
	over, err := historyOver(ctx, portal)
	if errors.Is(err, ErrNothingStored) {
		return true, nil
	}
	return over, err
}

// historyOver reports whether the whole history is stored. ErrNothingStored
// means the network cannot be asked yet.
func historyOver(ctx context.Context, portal *bridgev2.Portal) (bool, error) {
	db := portal.Bridge.DB
	task, err := db.BackfillTask.GetNextForPortal(ctx, portal.PortalKey, true)
	if err != nil {
		return false, fmt.Errorf("read history state: %w", err)
	} else if task != nil && task.IsDone {
		return true, nil
	}
	// The encrypted side asks for history without a message to start from.
	meta, ok := portal.Metadata.(*metaid.PortalMetadata)
	if ok && !meta.ThreadType.IsWhatsApp() {
		first, err := db.Message.GetFirstPortalMessage(ctx, portal.PortalKey)
		if err != nil {
			return false, fmt.Errorf("find the oldest message: %w", err)
		} else if first == nil {
			return false, ErrNothingStored
		}
	}
	return false, nil
}

// armHistoryTask makes the portal's task fetch exactly one page: a batch count
// of -1 is under the limit of 0. Without a task the request would never be
// answered.
func (e *Engine) armHistoryTask(ctx context.Context, portal *bridgev2.Portal, login *bridgev2.UserLogin) error {
	tasks := portal.Bridge.DB.BackfillTask
	task, err := tasks.GetNextForPortal(ctx, portal.PortalKey, true)
	if err != nil {
		return fmt.Errorf("read history state: %w", err)
	}
	if task == nil {
		task = &database.BackfillTask{PortalKey: portal.PortalKey}
	}
	if task.UserLoginID == "" {
		task.UserLoginID = login.ID
	}
	task.BatchCount = -1
	// Keeps the queue from taking the row on its own.
	task.NextDispatchMinTS = database.BackfillNextDispatchNever
	if err = tasks.Upsert(ctx, task); err != nil {
		return fmt.Errorf("prepare history request: %w", err)
	}
	return nil
}

// ErrNothingStored means a chat has no message to load older ones from.
var ErrNothingStored = errors.New("older messages can load only after a new one arrives")
