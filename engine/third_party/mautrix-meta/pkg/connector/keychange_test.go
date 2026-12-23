package connector

import (
	"context"
	"testing"
	"time"

	"go.mau.fi/whatsmeow"
	waTypes "go.mau.fi/whatsmeow/types"
	"go.mau.fi/whatsmeow/types/events"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/bridgeconfig"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"
)

func TestAChangedKeyIsTold(t *testing.T) {
	type change struct {
		chat networkid.PortalKey
		own  bool
		at   time.Time
	}
	var told []change
	main := &MetaConnector{Bridge: &bridgev2.Bridge{Config: &bridgeconfig.BridgeConfig{}, BackgroundCtx: context.Background()}}
	m := &MetaClient{Main: main, UserLogin: &bridgev2.UserLogin{UserLogin: &database.UserLogin{ID: "42"}}, E2EEClient: &whatsmeow.Client{}}
	at := time.UnixMilli(1_700_000_000_000)
	m.e2eeEventHandler(&events.IdentityChange{JID: waTypes.NewJID("7", waTypes.MessengerServer), Timestamp: at}) // nobody listens yet
	main.SetOnKeyChange(func(_ context.Context, chat networkid.PortalKey, own bool, at time.Time) {
		told = append(told, change{chat, own, at})
	})
	for _, user := range []string{"7", "42"} {
		m.e2eeEventHandler(&events.IdentityChange{JID: waTypes.JID{User: user, Device: 3, Server: waTypes.MessengerServer}, Timestamp: at})
	}
	want := []change{
		{networkid.PortalKey{ID: "7", Receiver: "42"}, false, at},
		{networkid.PortalKey{ID: "42", Receiver: "42"}, true, at},
	}
	if len(told) != 2 || told[0] != want[0] || told[1] != want[1] {
		t.Fatalf("told %+v, want %+v", told, want)
	}
}
