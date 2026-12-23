package connector

import (
	"context"

	"maunium.net/go/mautrix/bridgev2"

	"go.mau.fi/mautrix-meta/pkg/metaid"
)

// This file is Pigeon's, not upstream's: see PIGEON.md at the root of this copy.

// ThreadReadState is what the network says about how far the user has read a thread.
type ThreadReadState struct {
	// LastActivityMS is 0 when the user read the thread on another device: then only ReadUpToMS is known.
	LastActivityMS int64
	ReadUpToMS     int64
	// Quiet means the last activity is no message for the user to read: their own, or a line about the thread.
	Quiet bool
}

// SetOnThreadReadState sets what is told each thread's read state, once the bridge has handled the event
// that carried it, so the thread's room exists. Nothing is requested for it. Set it before the bridge starts.
func (m *MetaConnector) SetOnThreadReadState(tell func(context.Context, *bridgev2.Portal, ThreadReadState)) {
	m.onThreadReadState = tell
}

func (m *MetaConnector) tellThreadReadState(ctx context.Context, portal *bridgev2.Portal, state ThreadReadState) {
	if m.onThreadReadState != nil {
		m.onThreadReadState(ctx, portal, state)
	}
}

var _ bridgev2.RemotePostHandler = (*FBChatResync)(nil)

func (r *FBChatResync) PostHandle(ctx context.Context, portal *bridgev2.Portal) {
	var state ThreadReadState
	var admin bool
	var sender int64
	switch {
	case r.Raw != nil:
		state = ThreadReadState{LastActivityMS: r.Raw.LastActivityTimestampMs, ReadUpToMS: r.Raw.LastReadWatermarkTimestampMs}
		admin, sender = r.Raw.IsAdminSnippet, r.Raw.SnippetSenderContactId
	case r.Update != nil:
		state = ThreadReadState{LastActivityMS: r.Update.LastActivityTimestampMs, ReadUpToMS: r.Update.LastReadWatermarkTimestampMs}
		admin, sender = r.Update.IsAdminSnippet, r.Update.SnippetSenderContactId
	default:
		return
	}
	state.Quiet = admin || (sender != 0 && metaid.MakeUserLoginID(sender) == r.m.UserLogin.ID)
	r.m.Main.tellThreadReadState(ctx, portal, state)
}
