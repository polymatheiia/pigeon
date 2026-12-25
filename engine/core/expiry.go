package core

import (
	"context"
	"errors"
	"time"

	"pigeon/engine/localmatrix"
	"pigeon/engine/store"
)

// expiryEvery is how often the messages whose time has run out are looked for.
var expiryEvery = time.Minute

// expireMessages deletes the messages whose time has run out, until ctx ends. The bridge does it to the second, but
// only while it runs, and not for a restored message: a stopped account must not keep them.
func (e *Engine) expireMessages(ctx context.Context) {
	ticker := time.NewTicker(expiryEvery)
	defer ticker.Stop()
	for {
		if err := e.expireNow(ctx); err != nil && ctx.Err() == nil {
			e.log.Err(err).Msg("Failed to delete the messages whose time has run out")
		}
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
	}
}

// expireNow deletes what has run out. What fails does not keep the rest: the
// errors are returned together.
func (e *Engine) expireNow(ctx context.Context) error {
	// The timers that are noted already run out although no more could be taken.
	errs := []error{e.st.TakeTimers(ctx)}
	gone, err := e.st.Expired(ctx, time.Now().UnixMilli())
	if err != nil {
		return errors.Join(append(errs, err)...)
	}
	for _, m := range gone {
		paths, err := e.st.DeleteMessage(ctx, m.ID)
		if err != nil {
			errs = append(errs, err)
			continue
		}
		if err = store.RemoveFiles(paths); err != nil {
			e.log.Err(err).Msg("Failed to remove the file of a message whose time has run out")
		}
		e.sink(localmatrix.Event{Type: "message", ChatID: m.ChatID, MessageID: m.ID})
	}
	return errors.Join(errs...)
}
