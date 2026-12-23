package connector

import (
	"context"
	"time"

	"go.mau.fi/whatsmeow/types/events"
	"maunium.net/go/mautrix/bridgev2/networkid"

	"go.mau.fi/mautrix-meta/pkg/metaid"
)

// This file is Pigeon's, not upstream's: see PIGEON.md at the root of this copy.

type keyChangeFunc = func(ctx context.Context, chat networkid.PortalKey, own bool, at time.Time)

// SetOnKeyChange sets what is told when the encryption key of the person in an encrypted one-to-one chat
// changed, or of one of the user's own devices. The chat may not exist. Set it before the bridge starts.
func (m *MetaConnector) SetOnKeyChange(tell keyChangeFunc) {
	m.onKeyChange = tell
}

func (m *MetaClient) handleWAIdentityChange(evt *events.IdentityChange) {
	if m.Main.onKeyChange == nil {
		return
	}
	own := metaid.MakeUserLoginID(int64(evt.JID.UserInt())) == m.UserLogin.ID
	m.Main.onKeyChange(m.UserLogin.Log.WithContext(m.Main.Bridge.BackgroundCtx), m.makeWAPortalKey(evt.JID), own, evt.Timestamp)
}
