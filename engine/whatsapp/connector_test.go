package whatsapp_test

import (
	"context"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/whatsmeow/types"

	"unifiedmessenger/engine/core"
	"unifiedmessenger/engine/whatsapp"
)

var ctx = context.Background()

// The real connector, up to what needs no network: its tables are upgraded in
// the engine's own database and nobody is logged in.
func TestRealConnectorOpensWithoutNetwork(t *testing.T) {
	network, _, err := whatsapp.New()
	require.NoError(t, err)

	e, err := core.Open(ctx, core.Config{DataDir: t.TempDir(), Key: make([]byte, 32), Network: network})
	require.NoError(t, err)
	defer e.Close()

	in, err := e.LoggedIn(ctx)
	require.NoError(t, err)
	assert.False(t, in)
}

// Each of these makes WhatsApp traffic that the owner did not ask for.
func TestConfigAvoidsUnpacedTraffic(t *testing.T) {
	_, config, err := whatsapp.New()
	require.NoError(t, err)

	assert.False(t, config.URLPreviews)
	assert.False(t, config.EnableStatusBroadcast)
	assert.False(t, config.SendPresenceOnTyping)
	assert.False(t, config.DirectMediaAutoRequest)
	assert.False(t, config.HistorySync.MediaRequests.AutoRequestMedia)
	assert.False(t, config.HistorySync.BackwardsOnDemand)
	assert.False(t, config.HistorySync.RequestFullSync)
	assert.True(t, config.DisableViewOnce)
	// The client would otherwise go on connecting beyond the engine's limit.
	assert.False(t, config.InitialAutoReconnect)
}

// A call that comes in is a line in the thread only while upstream's switch is on: nothing here may turn it off, in
// the config this file makes or in the engine that opens it.
func TestCallStartNoticesSurviveTheOverrides(t *testing.T) {
	network, config, err := whatsapp.New()
	require.NoError(t, err)
	assert.True(t, config.CallStartNotices)

	e, err := core.Open(ctx, core.Config{DataDir: t.TempDir(), Key: make([]byte, 32), Network: network})
	require.NoError(t, err)
	defer e.Close()
	assert.True(t, config.CallStartNotices, "still on after the engine opened the connector")
}

// Names show as they are; upstream appends " (WA)" to every one.
func TestNamesHaveNoSuffix(t *testing.T) {
	_, config, err := whatsapp.New()
	require.NoError(t, err)
	jid := types.NewJID("15550100002", types.DefaultUserServer)

	assert.Equal(t, "Bob Smith", config.FormatDisplayname(jid, "", types.ContactInfo{FullName: "Bob Smith", PushName: "bobby"}))
	assert.Equal(t, "bobby", config.FormatDisplayname(jid, "", types.ContactInfo{PushName: "bobby"}))
	assert.Equal(t, "+15550100002", config.FormatDisplayname(jid, "", types.ContactInfo{}))
	assert.Equal(t, "Unknown user", config.FormatDisplayname(types.NewJID("123", types.HiddenUserServer), "", types.ContactInfo{}))
}

func TestPhoneFlowOffered(t *testing.T) {
	network, _, err := whatsapp.New()
	require.NoError(t, err)

	var ids []string
	for _, flow := range network.GetLoginFlows() {
		ids = append(ids, flow.ID)
	}
	assert.Contains(t, ids, "phone")
}
