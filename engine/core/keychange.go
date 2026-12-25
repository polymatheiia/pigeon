package core

import (
	"context"
	"fmt"
	"time"

	"go.mau.fi/mautrix-meta/pkg/connector"
	"maunium.net/go/mautrix/bridgev2/networkid"

	"pigeon/engine/localmatrix"
	"pigeon/engine/store"
)

// keyChangeNetwork is a network that says when the encryption key of the person
// in a one-to-one chat changed, or of one of the owner's own devices. For
// Messenger that is a change to the library: see
// third_party/mautrix-meta/PIGEON.md.
type keyChangeNetwork interface {
	SetOnKeyChange(func(ctx context.Context, chat networkid.PortalKey, own bool, at time.Time))
}

var _ keyChangeNetwork = (*connector.MetaConnector)(nil)

// sameKeyChange is how close two reports are one change: each device of a
// person can report it.
const sameKeyChange = time.Hour

// keyChanged puts a line in the chat, if there is one. It goes into the store
// and not through the bridge: there a line would count as the newest message,
// from which the bridge catches up on what was missed.
func (e *Engine) keyChanged(ctx context.Context, chat networkid.PortalKey, own bool, at time.Time) {
	if err := e.noteKeyChange(ctx, chat, own, at); err != nil {
		e.log.Err(err).Msg("Failed to note a changed encryption key")
	}
}

func (e *Engine) noteKeyChange(ctx context.Context, key networkid.PortalKey, own bool, at time.Time) error {
	br, err := e.bridge()
	if err != nil {
		return err
	}
	portal, err := br.GetExistingPortalByKey(ctx, key)
	if err != nil || portal == nil || portal.MXID == "" {
		return err
	}
	e.keyChangeMu.Lock()
	defer e.keyChangeMu.Unlock()
	chat, found, err := e.st.Chat(ctx, string(portal.MXID))
	if err != nil || !found {
		return err
	}
	// Messages may have come in between two reports, so not only the last one counts.
	// The same words: a key of the owner's own is another change than one of the other person.
	body := keyChangeLine(chat.Name, own)
	noted, err := e.st.HasNotice(ctx, chat.ID, store.NoticeKeyChanged, body, at.Add(-sameKeyChange).UnixMilli(), at.UnixMilli())
	if err != nil || noted {
		return err
	}
	line := store.Message{ID: newMessageID(), ChatID: chat.ID, Body: body,
		TimestampMS: at.UnixMilli(), Notice: store.NoticeKeyChanged}
	if _, err = e.st.UpsertMessage(ctx, line); err != nil {
		return err
	}
	e.sink(localmatrix.Event{Type: "message", ChatID: chat.ID, MessageID: line.ID})
	return nil
}

func keyChangeLine(name string, own bool) string {
	if own {
		return "The encryption key of one of your own devices changed."
	}
	if name == "" {
		name = "this person"
	}
	return fmt.Sprintf("The encryption key of %s changed. This happens when they install the app again or change phones.", name)
}
