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

	"pigeon/engine/core"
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

func TestHistoryFollowsFromTheLinkToTheArchive(t *testing.T) {
	n := &Network{}
	var told []string
	n.SetOnHistory(func(state string) { told = append(told, state) })
	first := login(&signalid.UserLoginMetadata{})
	n.watchHistory(first, client(&libsignalgo.BackupKey{1}))
	assert.Equal(t, core.HistoryPending, n.HistoryState())
	first.Log.Info().Msg("Fetching transfer archive before syncing chats")
	first.Log.Error().Msg("Failed to fetch and process transfer archive")
	assert.Equal(t, core.HistoryFailed, n.HistoryState())
	first.Log.Info().Msg("Something else")

	again := login(&signalid.UserLoginMetadata{})
	n.watchHistory(again, client(&libsignalgo.BackupKey{1}))
	// The wait that was ended says so late.
	first.Log.Error().Msg("Failed to request transfer archive")
	assert.Equal(t, core.HistoryPending, n.HistoryState())
	again.Log.Info().Msg("Transfer archive fetched and processed, syncing chats")
	assert.Equal(t, core.HistoryDone, n.HistoryState())
	assert.Equal(t, []string{core.HistoryPending, core.HistoryFailed, core.HistoryDone}, told)

	// Nothing to wait for: it came before, or the phone does not send it.
	n.watchHistory(login(&signalid.UserLoginMetadata{ChatsSynced: true}), client(&libsignalgo.BackupKey{1}))
	assert.Equal(t, core.HistoryDone, n.HistoryState())
	n.watchHistory(login(&signalid.UserLoginMetadata{}), client(nil))
	assert.Empty(t, n.HistoryState())

	// A new bridge, after a log out say, has loaded no login yet.
	old := login(&signalid.UserLoginMetadata{})
	n.watchHistory(old, client(&libsignalgo.BackupKey{1}))
	n.SetOnHistory(func(string) {})
	assert.Empty(t, n.HistoryState())
	old.Log.Error().Msg("Failed to request transfer archive")
	assert.Empty(t, n.HistoryState())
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
