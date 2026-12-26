package core

import (
	"context"
	"fmt"
	"time"

	"maunium.net/go/mautrix/bridgev2"
)

// listedEvery is how often a running first login is checked for having listed
// all its chats.
var listedEvery = time.Minute

// takeMissed lets a chat with nothing stored here take what it missed. Messenger
// hands that over together with the chat, and with 0 the bridge drops it. An
// encrypted chat costs one request when it first appears, so this waits until a
// first login has listed all of them.
//
// The bridge may be running and reads the number without a lock. It is one word,
// so a reader gets the old or the new one, and either is right at that moment.
//
//go:norace
func takeMissed(br *bridgev2.Bridge) {
	br.Config.Backfill.MaxInitialMessages = 1
}

// takeMissedOnceListed does it for a first login that lists its chats while the
// bridge runs. It returns when that is done or ctx ends.
func (e *Engine) takeMissedOnceListed(ctx context.Context, br *bridgev2.Bridge) {
	ticker := time.NewTicker(listedEvery)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
		}
		if listed, err := e.chatsListed(ctx, br); err != nil {
			if ctx.Err() == nil {
				e.log.Err(err).Msg("Failed to check whether the chats are listed")
			}
		} else if listed {
			takeMissed(br)
			return
		}
	}
}

// chatsListed says that a login is stored and that every stored login has
// listed all its chats, so that the ones still to appear come one by one.
func (e *Engine) chatsListed(ctx context.Context, br *bridgev2.Bridge) (bool, error) {
	logins, err := br.DB.UserLogin.GetAllForUser(ctx, owner)
	if err != nil {
		return false, fmt.Errorf("read logins: %w", err)
	}
	listed := chatsListed
	if e.cfg.Profile.ChatsListed != nil {
		listed = e.cfg.Profile.ChatsListed
	}
	for _, login := range logins {
		if !listed(login) {
			return false, nil
		}
	}
	return len(logins) > 0, nil
}
