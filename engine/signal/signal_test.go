//go:build signal

package signal

import (
	"context"
	"fmt"
	"testing"

	"github.com/google/uuid"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-signal/pkg/libsignalgo"
	"go.mau.fi/mautrix-signal/pkg/signalmeow"
	"maunium.net/go/mautrix/bridgev2/networkid"

	"pigeon/engine/core"
	"pigeon/engine/localmatrix"
)

func TestLibsignalMakesAKeyPair(t *testing.T) {
	require.NoError(t, CheckLibrary())
}

// With no login nothing is sent anywhere: this only opens the store.
func TestAnEngineOpensItsStoreWithNoLogin(t *testing.T) {
	network, config, err := New()
	require.NoError(t, err)
	assert.Equal(t, "Pigeon", config.DeviceName)
	assert.False(t, config.IdentityChangeNotices)
	e, err := core.Open(context.Background(), core.Config{
		DataDir: t.TempDir(), Key: make([]byte, 32), Network: network, Profile: Profile(Source),
	})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	halted, code := e.Halted()
	assert.False(t, halted, code)
	loggedIn, err := e.LoggedIn(context.Background())
	require.NoError(t, err)
	assert.False(t, loggedIn)
}

func TestStateHalt(t *testing.T) {
	for _, c := range []struct {
		status, detail, goError, code string
		record, halt                  bool
	}{
		{"BAD_CREDENTIALS", "signal-logged-out", "", "signal-logged-out", true, true},
		{"BAD_CREDENTIALS", "signal-not-logged-in", "", "signal-not-logged-in", true, true},
		{"TRANSIENT_DISCONNECT", "signal-rate-limited", "", "signal-rate-limited", true, true},
		{"UNKNOWN_ERROR", "signal-connection-failed", "", "signal-connection-failed", false, true},
		{"TRANSIENT_DISCONNECT", "signal-disconnected", "", "", false, false},
		{"TRANSIENT_DISCONNECT", "signal-idle-primary-device", "", "", false, false},
		{"TRANSIENT_DISCONNECT", "signal-connection-error", "unexpected status opening websocket: 499 ", "client-outdated", true, true},
		{"UNKNOWN_ERROR", "signal-something-new", "", "signal-something-new", true, true},
		{"CONNECTED", "", "", "", false, false},
	} {
		code, record, halt := stateHalt(localmatrix.Event{Type: "state", Status: c.status, Detail: c.detail, GoError: c.goError})
		assert.Equal(t, []any{c.code, c.record, c.halt}, []any{code, record, halt}, c.detail)
	}
}

func TestARateLimitHalts(t *testing.T) {
	err := fmt.Errorf("%w (send returned 429)", signalmeow.ErrRateLimited)
	assert.ErrorIs(t, err, Profile(Source).AccountErrors[0].Err)
}

func TestChangedKeyNamesTheChat(t *testing.T) {
	self, other := uuid.New(), uuid.New()
	chat, own, ok := changedKey("login", self, libsignalgo.NewACIServiceID(other))
	require.True(t, ok)
	assert.False(t, own)
	assert.Equal(t, networkid.PortalKey{ID: networkid.PortalID(other.String()), Receiver: "login"}, chat)
	_, own, _ = changedKey("login", self, libsignalgo.NewACIServiceID(self))
	assert.True(t, own)
	_, _, ok = changedKey("login", self, libsignalgo.NewPNIServiceID(other))
	assert.False(t, ok)
}
