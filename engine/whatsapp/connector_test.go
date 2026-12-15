package whatsapp_test

import (
	"context"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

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
