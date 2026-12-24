package core

import (
	"context"
	"testing"

	"github.com/rs/zerolog"
	zlog "github.com/rs/zerolog/log"
	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"

	"pigeon/engine/fakenet"
	"pigeon/engine/store"
)

// A line logged to the process-wide logger does not say whose it is: with
// several accounts in one process it must not stop the session's own.
func TestOnlyTheEnginesOwnLogLinesStopIt(t *testing.T) {
	saved, savedDefault := zlog.Logger, zerolog.DefaultContextLogger
	t.Cleanup(func() { zlog.Logger, zerolog.DefaultContextLogger = saved, savedDefault })
	home := open(t, t.TempDir(), fakenet.New(), nil)
	<-home.Started()
	second, err := Open(ctx, Config{DataDir: t.TempDir(), Key: make([]byte, 32), Network: fakenet.New(), Profile: MessengerProfile("messenger2")})
	require.NoError(t, err)
	t.Cleanup(second.Close)
	<-second.Started()

	zlog.Logger.Error().Err(httpclient.ErrCheckpointRequired).Msg("a library's line")
	zerolog.Ctx(context.Background()).Err(httpclient.ErrCheckpointRequired).Msg("a line with no logger of its own")
	assert.False(t, halted(home))
	assert.False(t, halted(second))

	zerolog.Ctx(second.Context()).Err(httpclient.ErrCheckpointRequired).Msg("the second account's line")
	require.True(t, halted(second))
	assert.False(t, halted(home))
}

// The slots of a kind are ordinary networks to the registry, each on its own.
func TestSlotsOfAKindAreNetworksOfTheirOwn(t *testing.T) {
	e, _, _ := loggedIn(t)
	first := linkedExternal(t, e, "whatsapp1", "w", Member{Name: "Ola"})
	second := linkedExternal(t, e, "whatsapp2", "w", Member{Name: "Ola"})
	messenger2 := linkedExternal(t, e, "messenger2", "w", Member{Name: "Ola", Phone: "+48600100200"})
	require.NoError(t, e.LinkChats(ctx, first.ref(), second.ref()))
	tell(t, e, []Member{first, second, messenger2})

	person, err := e.PersonOf(ctx, first.ref())
	require.NoError(t, err)
	same, err := e.PersonOf(ctx, second.ref())
	require.NoError(t, err)
	assert.Equal(t, person, same)

	folder, err := e.CreateFolder(ctx, "second", "", store.FolderRules{Networks: []string{"messenger2"}})
	require.NoError(t, err)
	rows, err := e.FolderPeople(ctx, folder)
	require.NoError(t, err)
	require.Len(t, rows, 1)
	require.Len(t, rows[0].Members, 1)
	assert.Equal(t, "messenger2", rows[0].Members[0].Network)

	require.Error(t, e.ForgetNetwork(ctx, store.NetworkMessenger))
	require.NoError(t, e.LinkChat(ctx, store.NetworkMessenger, "w", false))
	require.NoError(t, e.ForgetNetwork(ctx, "messenger2"))
	gone, err := e.PersonOf(ctx, messenger2.ref())
	require.NoError(t, err)
	assert.Zero(t, gone)
	kept, err := e.PersonOf(ctx, store.ChatRef{Network: store.NetworkMessenger, ChatID: "w"})
	require.NoError(t, err)
	assert.NotZero(t, kept)
}

// Every Telegram slot tells numbers, as the first one does; a Messenger one does not.
func TestEveryTelegramSlotTellsNumbers(t *testing.T) {
	e, _, _ := loggedIn(t)
	wa := linkedExternal(t, e, "whatsapp3", "w1", Member{Name: "Ania K", Phone: "+48 600 100 200"})
	tg := linkedExternal(t, e, "telegram4", "t1", Member{Name: "Anna", Phone: "48600100200"})
	m2 := linkedExternal(t, e, "messenger2", "m1", Member{Name: "Zed", Phone: "48600100200"})
	got := suggestions(t, e, wa, tg, m2)
	require.Len(t, got, 1)
	assert.Equal(t, "phone", got[0].Reason)
	assert.ElementsMatch(t, []string{"whatsapp3", "telegram4"}, []string{got[0].A.Network, got[0].B.Network})
}
