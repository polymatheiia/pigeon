package core

import (
	"context"

	"go.mau.fi/mautrix-meta/pkg/connector"
	"maunium.net/go/mautrix/bridgev2"

	"pigeon/engine/localmatrix"
)

// readStateNetwork is a network that says how far the owner has read each chat
// it lists. For Messenger that is a change to the library: see
// third_party/mautrix-meta/PIGEON.md.
type readStateNetwork interface {
	SetOnThreadReadState(func(context.Context, *bridgev2.Portal, connector.ThreadReadState))
}

var _ readStateNetwork = (*connector.MetaConnector)(nil)

// threadReadState marks a chat with no incoming message stored here as the
// network has it. A first login lists the chats without their messages, so
// nothing else would say that one is unread. Once there are messages, they and
// the receipts decide. It notifies of nothing.
func (e *Engine) threadReadState(ctx context.Context, portal *bridgev2.Portal, state connector.ThreadReadState) {
	if portal.MXID == "" {
		return
	}
	if err := e.takeReadState(ctx, string(portal.MXID), state); err != nil {
		e.log.Err(err).Msg("Failed to take over whether a chat is read")
	}
}

func (e *Engine) takeReadState(ctx context.Context, chatID string, state connector.ThreadReadState) error {
	if newest, err := e.st.NewestIncomingID(ctx, chatID); err != nil || newest != "" {
		return err
	}
	seen, err := e.st.SeenMS(ctx, chatID)
	if err != nil {
		return err
	}
	switch {
	case state.LastActivityMS == 0 && state.ReadUpToMS == 0:
		return nil
	case state.LastActivityMS > max(state.ReadUpToMS, seen) && !state.Quiet:
		if changed, err := e.st.SetUnread(ctx, chatID, true); err != nil || !changed {
			return err
		}
		e.sink(localmatrix.Event{Type: "chat", ChatID: chatID})
	default:
		if changed, err := e.st.SetUnread(ctx, chatID, false); err != nil || !changed {
			return err
		}
		e.sink(localmatrix.Event{Type: "read", ChatID: chatID})
	}
	return nil
}
