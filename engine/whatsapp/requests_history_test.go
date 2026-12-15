package whatsapp

import (
	"context"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-whatsapp/pkg/connector"
	"go.mau.fi/mautrix-whatsapp/pkg/connector/wadb"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/proto/waCommon"
	"go.mau.fi/whatsmeow/proto/waHistorySync"
	"go.mau.fi/whatsmeow/proto/waWeb"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/types"
	"google.golang.org/protobuf/proto"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"

	"unifiedmessenger/engine/core"
)

// TestOwnerWroteInHistoryReadsTheConnectorsTables stores history as the
// connector does, in the real tables, and asks the real reader.
func TestOwnerWroteInHistoryReadsTheConnectorsTables(t *testing.T) {
	ctx := context.Background()
	network, _, err := New()
	require.NoError(t, err)
	e, err := core.Open(ctx, core.Config{DataDir: t.TempDir(), Key: make([]byte, 32), Network: network})
	require.NoError(t, err)
	defer e.Close()
	wa := network.(*connector.WhatsAppConnector)

	// The history tables hang off a login of the bridge.
	bridgeID := wa.DB.Conversation.BridgeID
	_, err = wa.DB.Exec(ctx, `INSERT INTO "user" (bridge_id, mxid) VALUES ($1, '@me:um')`, bridgeID)
	require.NoError(t, err)
	_, err = wa.DB.Exec(ctx, `INSERT INTO user_login (bridge_id, user_mxid, id, remote_name, metadata) VALUES ($1, '@me:um', 'login', '', '{}')`, bridgeID)
	require.NoError(t, err)

	store1 := func(chat types.JID, msgID string, fromMe bool) {
		data, err := proto.Marshal(&waHistorySync.HistorySyncMsg{
			Message: &waWeb.WebMessageInfo{Key: &waCommon.MessageKey{FromMe: proto.Bool(fromMe)}},
		})
		require.NoError(t, err)
		require.NoError(t, wa.DB.Conversation.Put(ctx, &wadb.Conversation{UserLoginID: "login", ChatJID: chat, LastMessageTimestamp: time.Now()}))
		sender := chat
		require.NoError(t, wa.DB.Message.Put(ctx, "login", chat, []*wadb.HistorySyncMessageTuple{{
			Info:    &types.MessageInfo{MessageSource: types.MessageSource{Sender: sender, IsFromMe: fromMe}, ID: msgID, Timestamp: time.Now()},
			Message: data,
		}}))
	}
	theyOnly := types.NewJID("48111", types.DefaultUserServer)
	bothWays := types.NewJID("48222", types.DefaultUserServer)
	store1(theyOnly, "1", false)
	store1(bothWays, "2", false)
	store1(bothWays, "3", true)

	client := &connector.WhatsAppClient{
		Main:      wa,
		UserLogin: &bridgev2.UserLogin{UserLogin: &database.UserLogin{ID: "login"}},
		Client:    &whatsmeow.Client{Store: &store.Device{LIDs: &numbers{}}},
	}
	contacts := waContacts{client}
	wrote, err := contacts.OwnerWroteInHistory(ctx, "48222@s.whatsapp.net")
	require.NoError(t, err)
	assert.True(t, wrote)
	wrote, err = contacts.OwnerWroteInHistory(ctx, "48111@s.whatsapp.net")
	require.NoError(t, err)
	assert.False(t, wrote)
	wrote, err = contacts.OwnerWroteInHistory(ctx, "48333@s.whatsapp.net")
	require.NoError(t, err)
	assert.False(t, wrote)
}
