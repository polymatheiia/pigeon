package whatsapp

import (
	"context"
	"time"

	"go.mau.fi/mautrix-whatsapp/pkg/connector"
	"go.mau.fi/mautrix-whatsapp/pkg/waid"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/networkid"
)

// Network is upstream's connector, which also tells when an encryption key
// changed. Upstream drops that, or makes a bridge message of it with
// IdentityChangeNotices, which must stay off: see core/keychange.go.
type Network struct {
	*connector.WhatsAppConnector
	onKeyChange func(ctx context.Context, chat networkid.PortalKey, own bool, at time.Time)
}

// SetOnKeyChange sets what is told of a changed key. Set it before the bridge
// starts.
func (n *Network) SetOnKeyChange(tell func(ctx context.Context, chat networkid.PortalKey, own bool, at time.Time)) {
	n.onKeyChange = tell
}

// LoadUserLogin makes the login's client as upstream does, before it connects,
// and listens to it.
func (n *Network) LoadUserLogin(ctx context.Context, login *bridgev2.UserLogin) error {
	if err := n.WhatsAppConnector.LoadUserLogin(ctx, login); err != nil {
		return err
	}
	wa, ok := login.Client.(*connector.WhatsAppClient)
	if !ok || wa.Client == nil {
		return nil
	}
	background := login.Log.WithContext(n.Bridge.BackgroundCtx)
	wa.Client.AddEventHandler(func(raw any) {
		evt, ok := raw.(*events.IdentityChange)
		if !ok || n.onKeyChange == nil {
			return
		}
		jid := evt.JID
		own := wa.IsOwnJID(jid)
		// A chat goes by the hidden number once that is known.
		if jid.Server == types.DefaultUserServer {
			lid := wa.GetStore().GetLID()
			if !own {
				var err error
				if lid, err = wa.GetStore().LIDs.GetLIDForPN(background, jid); err != nil {
					login.Log.Err(err).Msg("Failed to look up whose encryption key changed")
				}
			}
			if !lid.IsEmpty() {
				jid = lid
			}
		}
		chat := networkid.PortalKey{ID: waid.MakePortalID(jid), Receiver: login.ID}
		n.onKeyChange(background, chat, own, evt.Timestamp)
	})
	return nil
}
