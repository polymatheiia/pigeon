package whatsapp

import (
	"context"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-whatsapp/pkg/connector"
	"go.mau.fi/mautrix-whatsapp/pkg/waid"
	"go.mau.fi/whatsmeow/proto/waAdv"
	"go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"

	"pigeon/engine/core"
)

type keyChange struct {
	chat networkid.PortalKey
	own  bool
	at   time.Time
}

// The real connector and the real client, which nothing connects: an event the
// client hands out reaches the hook.
func TestAChangedKeyIsTold(t *testing.T) {
	ctx := context.Background()
	network, _, err := New()
	require.NoError(t, err)
	e, err := core.Open(ctx, core.Config{DataDir: t.TempDir(), Key: make([]byte, 32), Network: network})
	require.NoError(t, err)
	defer e.Close()
	wa := network.(*Network).WhatsAppConnector

	const me = "15550100001"
	device := wa.DeviceStore.NewDevice()
	jid := types.JID{User: me, Device: 1, Server: types.DefaultUserServer}
	device.ID = &jid
	device.LID = types.JID{User: "900", Device: 1, Server: types.HiddenUserServer}
	device.Account = &waAdv.ADVSignedDeviceIdentity{Details: []byte{1}, AccountSignature: make([]byte, 64), AccountSignatureKey: make([]byte, 32), DeviceSignature: make([]byte, 64)}
	require.NoError(t, wa.DeviceStore.PutDevice(ctx, device))
	var told []keyChange
	network.(*Network).SetOnKeyChange(func(_ context.Context, chat networkid.PortalKey, own bool, at time.Time) {
		told = append(told, keyChange{chat, own, at})
	})
	login := &bridgev2.UserLogin{
		UserLogin: &database.UserLogin{ID: waid.MakeUserLoginID(jid), Metadata: &waid.UserLoginMetadata{WADeviceID: 1}},
		Bridge:    wa.Bridge,
	}
	require.NoError(t, network.LoadUserLogin(ctx, login))
	client := login.Client.(*connector.WhatsAppClient).Client
	bobPhone, bobLID := types.NewJID("48111", types.DefaultUserServer), types.NewJID("777", types.HiddenUserServer)
	require.NoError(t, client.Store.LIDs.PutLIDMapping(ctx, bobLID, bobPhone))

	at := time.UnixMilli(1_700_000_000_000)
	for _, from := range []types.JID{bobPhone, {User: "777", Device: 3, Server: types.HiddenUserServer}, types.NewJID("48222", types.DefaultUserServer), jid.ToNonAD()} {
		client.DangerousInternals().DispatchEvent(&events.IdentityChange{JID: from, Timestamp: at})
	}
	chat := func(id string) networkid.PortalKey {
		return networkid.PortalKey{ID: networkid.PortalID(id), Receiver: me}
	}
	require.Equal(t, []keyChange{
		{chat("777@lid"), false, at},
		{chat("777@lid"), false, at},
		{chat("48222@s.whatsapp.net"), false, at},
		{chat("900@lid"), true, at},
	}, told)
}
