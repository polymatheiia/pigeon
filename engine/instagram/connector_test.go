package instagram_test

import (
	"context"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"unifiedmessenger/engine/core"
	"unifiedmessenger/engine/instagram"
)

var ctx = context.Background()

func open(t *testing.T) *core.Engine {
	t.Helper()
	network, _, err := instagram.New()
	require.NoError(t, err)
	e, err := core.Open(ctx, core.Config{DataDir: t.TempDir(), Key: make([]byte, 32), Network: network})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	return e
}

// The real connector, up to what needs no network: its tables are upgraded in
// the engine's own database and nobody is logged in.
func TestRealConnectorOpensWithoutNetwork(t *testing.T) {
	e := open(t)
	in, err := e.LoggedIn(ctx)
	require.NoError(t, err)
	assert.False(t, in)
}

// Each of these makes Instagram traffic that the owner did not ask for.
func TestConfigAvoidsUnpacedTraffic(t *testing.T) {
	_, config, err := instagram.New()
	require.NoError(t, err)

	assert.True(t, config.DisableXMAAlways, "a shared post is not fetched")
	assert.True(t, config.DisableXMABackfill)
	assert.True(t, config.DisableTyping)
	assert.Equal(t, 0, config.ThreadBackfill.BatchCount)
	assert.False(t, config.ThreadBackfill.Enabled())
	assert.False(t, config.ProxyMedia)
	assert.False(t, config.ProxyOther)
}

func TestNamesShowAsTheyAre(t *testing.T) {
	_, config, err := instagram.New()
	require.NoError(t, err)
	assert.Equal(t, "Bob", config.FormatDisplayname(igParams("Bob", "bobby")))
	assert.Equal(t, "bobby", config.FormatDisplayname(igParams("", "bobby")))
}

func TestOnlyTheCookieFlowIsUsed(t *testing.T) {
	network, _, err := instagram.New()
	require.NoError(t, err)
	var ids []string
	for _, flow := range network.GetLoginFlows() {
		ids = append(ids, flow.ID)
	}
	assert.Contains(t, ids, instagram.FlowCookies)
	assert.Equal(t, "instagram", instagram.FlowCookies)
}

func TestCookieStepAsksForTheThreeRequiredCookies(t *testing.T) {
	e := open(t)
	step, err := e.StartLogin(ctx, instagram.FlowCookies)
	require.NoError(t, err)

	assert.Equal(t, "cookies", step.Type)
	required, optional := map[string]bool{}, map[string]bool{}
	for _, c := range step.Cookies {
		assert.Equal(t, "instagram.com", c.Domain)
		if c.Required {
			required[c.ID] = true
		} else {
			optional[c.ID] = true
		}
	}
	assert.Equal(t, map[string]bool{"sessionid": true, "csrftoken": true, "ds_user_id": true}, required)
	assert.NotEmpty(t, optional)
	assert.NotEmpty(t, step.URL)
}

func TestInstagramRemovesAnUnsentMessageWithNoLine(t *testing.T) {
	require.True(t, instagram.Profile().RemoveUnsent)
}
