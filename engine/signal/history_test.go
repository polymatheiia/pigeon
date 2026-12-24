//go:build signal

package signal

import (
	"os"
	"path/filepath"
	"reflect"
	"runtime"
	"testing"

	"github.com/google/uuid"
	"github.com/rs/zerolog"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-signal/pkg/connector"
	"go.mau.fi/mautrix-signal/pkg/libsignalgo"
	"go.mau.fi/mautrix-signal/pkg/signalid"
	"go.mau.fi/mautrix-signal/pkg/signalmeow"
	"go.mau.fi/mautrix-signal/pkg/signalmeow/store"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
)

// nothing takes a log that nobody reads.
type nothing struct{}

func (nothing) Write(p []byte) (int, error) { return len(p), nil }

func newDevice(aci uuid.UUID, key *libsignalgo.BackupKey) *store.Device {
	return &store.Device{DeviceData: store.DeviceData{ACI: aci, EphemeralBackupKey: key}}
}

func login(meta *signalid.UserLoginMetadata) *bridgev2.UserLogin {
	return &bridgev2.UserLogin{
		UserLogin: &database.UserLogin{ID: "login", Metadata: meta},
		Log:       zerolog.New(nothing{}),
	}
}

func client(key *libsignalgo.BackupKey) *connector.SignalClient {
	c := &connector.SignalClient{Client: &signalmeow.Client{}}
	c.Client.Store = newDevice(uuid.New(), key)
	return c
}

func TestHistoryIsPendingFromTheLinkToTheArchive(t *testing.T) {
	n := &Network{}
	ul := login(&signalid.UserLoginMetadata{})
	n.watchHistory(ul, client(&libsignalgo.BackupKey{1}))
	assert.True(t, n.HistoryPending())
	ul.Log.Info().Msg("Fetching transfer archive before syncing chats")
	assert.True(t, n.HistoryPending())
	ul.Log.Info().Msg("Transfer archive fetched and processed, syncing chats")
	assert.False(t, n.HistoryPending())

	// Nothing to wait for: it came before, or the phone does not send it.
	for _, c := range []struct {
		synced bool
		key    *libsignalgo.BackupKey
	}{{synced: true, key: &libsignalgo.BackupKey{1}}, {}} {
		n.watchHistory(login(&signalid.UserLoginMetadata{ChatsSynced: c.synced}), client(c.key))
		assert.False(t, n.HistoryPending())
	}
}

// The lines are all that says how the hand over went.
func TestUpstreamStillLogsTheHistoryLines(t *testing.T) {
	file, _ := runtime.FuncForPC(reflect.ValueOf((*connector.SignalClient).FetchMessages).Pointer()).FileLine(0)
	source, err := os.ReadFile(filepath.Join(filepath.Dir(file), "chatsync.go"))
	require.NoError(t, err)
	for line := range historyLines {
		assert.Contains(t, string(source), `"`+line+`"`)
	}
}
