//go:build signal

package signal

import (
	"context"
	"testing"

	"github.com/google/uuid"
	"github.com/rs/zerolog"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-signal/pkg/libsignalgo"
	"go.mau.fi/mautrix-signal/pkg/signalid"
	"go.mau.fi/mautrix-signal/pkg/signalmeow/store"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"

	"pigeon/engine/core"
)

// The library stores a scanned device before the bridge makes its login.
func TestAScanOfAnotherAccountIsUnlinkedBeforeItConnects(t *testing.T) {
	ctx := context.Background()
	network, _, err := New()
	require.NoError(t, err)
	n := network.(*Network)
	e, err := core.Open(ctx, core.Config{
		DataDir: t.TempDir(), Key: make([]byte, 32), Network: network, Profile: Profile(Source),
	})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	var unlinked []uuid.UUID
	n.unlink = func(_ context.Context, device *store.Device) error {
		unlinked = append(unlinked, device.ACI)
		return nil
	}
	link := func(aci uuid.UUID) *bridgev2.UserLogin {
		pair, err := libsignalgo.GenerateIdentityKeyPair()
		require.NoError(t, err)
		require.NoError(t, n.Store.PutDevice(ctx, &store.DeviceData{ACI: aci, DeviceID: 2, ACIIdentityKeyPair: pair}))
		return &bridgev2.UserLogin{
			UserLogin: &database.UserLogin{ID: signalid.MakeUserLoginID(aci), Metadata: &signalid.UserLoginMetadata{}},
			Log:       zerolog.Nop(),
		}
	}
	mine, other := uuid.New(), uuid.New()
	n.ExpectAccount(signalid.MakeUserLoginID(mine))

	refused := link(other)
	assert.ErrorIs(t, n.LoadUserLogin(ctx, refused), core.ErrOtherAccount)
	assert.Nil(t, refused.Client)
	assert.Equal(t, []uuid.UUID{other}, unlinked)
	device, err := n.Store.DeviceByACI(ctx, other)
	require.NoError(t, err)
	assert.Nil(t, device)

	for _, expected := range []networkid.UserLoginID{signalid.MakeUserLoginID(mine), ""} {
		n.ExpectAccount(expected)
		own := link(mine)
		require.NoError(t, n.LoadUserLogin(ctx, own))
		assert.NotNil(t, own.Client)
	}
	assert.Len(t, unlinked, 1)
}
