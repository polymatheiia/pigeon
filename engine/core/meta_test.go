package core

import (
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/connector"
)

func TestMetaConfig(t *testing.T) {
	_, config, err := NewMeta()
	require.NoError(t, err)

	assert.True(t, config.E2EEBackfill)
	assert.Equal(t, 5*time.Second, config.ThreadBackfill.BatchDelay)
	assert.Equal(t, -1, config.ThreadBackfill.BatchCount)
	assert.True(t, config.CacheConnectionState)
	assert.Equal(t, "Bob", config.FormatDisplayname(connector.DisplaynameParams{DisplayName: "Bob"}), "the example config is loaded")
}

func openMeta(t *testing.T) *Engine {
	t.Helper()
	network, _, err := NewMeta()
	require.NoError(t, err)
	e, err := Open(ctx, Config{DataDir: t.TempDir(), Key: make([]byte, 32), Network: network})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	return e
}

func TestMetaOpensWithoutLogin(t *testing.T) {
	e := openMeta(t)

	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	assert.Empty(t, chats)
	notHalted(t, e)
}

// Resume initializes the same connector on a new bridge.
func TestMetaResumes(t *testing.T) {
	e := openMeta(t)
	e.halt("test")

	require.NoError(t, e.Resume(resumeConfirmation))

	notHalted(t, e)
}
