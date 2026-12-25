//go:build signal

package signal

import (
	"context"
	"time"

	"github.com/google/uuid"
	"go.mau.fi/mautrix-signal/pkg/connector"
	"go.mau.fi/mautrix-signal/pkg/libsignalgo"
	"go.mau.fi/mautrix-signal/pkg/signalid"
	"go.mau.fi/mautrix-signal/pkg/signalmeow/events"
	"go.mau.fi/mautrix-signal/pkg/signalmeow/store"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/networkid"

	"pigeon/engine/core"
)

// Network is upstream's connector, which also tells when a safety number's key
// changed. Upstream drops that, or makes a bridge message of it with
// IdentityChangeNotices, which must stay off: see core/keychange.go.
type Network struct {
	*connector.SignalConnector
	onKeyChange func(ctx context.Context, chat networkid.PortalKey, own bool, at time.Time)
	history     history
	expected    expected
	// unlink is where tests put another than unlinkDevice.
	unlink func(context.Context, *store.Device) error
}

// SetOnKeyChange sets what is told of a changed key. Set it before the bridge
// starts.
func (n *Network) SetOnKeyChange(tell func(ctx context.Context, chat networkid.PortalKey, own bool, at time.Time)) {
	n.onKeyChange = tell
}

// LoadUserLogin makes the login's client as upstream does, before it connects,
// and listens to it.
func (n *Network) LoadUserLogin(ctx context.Context, login *bridgev2.UserLogin) error {
	if n.refuses(login.ID) {
		if err := n.discard(ctx, login); err != nil {
			login.Log.Err(err).Msg("Failed to remove the refused device")
		}
		return core.ErrOtherAccount
	}
	if err := n.SignalConnector.LoadUserLogin(ctx, login); err != nil {
		return err
	}
	client, ok := login.Client.(*connector.SignalClient)
	if !ok || client.Client == nil {
		return nil
	}
	n.watchHistory(login, client)
	background := login.Log.WithContext(n.Bridge.BackgroundCtx)
	upstream := client.Client.EventHandler
	client.Client.EventHandler = func(evt events.SignalEvent) bool {
		if change, ok := evt.(*events.IdentityChange); ok && n.onKeyChange != nil {
			if chat, own, ok := changedKey(login.ID, client.Client.Store.ACI, change.ServiceID); ok {
				n.onKeyChange(background, chat, own, time.Now())
			}
		}
		return upstream(evt)
	}
	return nil
}

// changedKey is the chat with whoever's key changed. The key behind a phone
// number alone (PNI) is not the one that messages are encrypted to.
func changedKey(login networkid.UserLoginID, self uuid.UUID, who libsignalgo.ServiceID) (chat networkid.PortalKey, own, ok bool) {
	if who.Type != libsignalgo.ServiceIDTypeACI {
		return networkid.PortalKey{}, false, false
	}
	return networkid.PortalKey{ID: signalid.MakeDMPortalID(who), Receiver: login}, who.UUID == self, true
}

var (
	_ core.AccountExpecter = (*Network)(nil)
	_ core.HistoryNetwork  = (*Network)(nil)
)
