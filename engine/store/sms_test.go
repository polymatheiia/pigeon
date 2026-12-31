package store

import (
	"testing"

	"github.com/stretchr/testify/require"
)

func TestABackupHoldsNothingOfAnSMSChat(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "Anna", Network: "messenger"}))
	person, err := s.LinkChat(ctx, "messenger", "c1", false)
	require.NoError(t, err)
	other, err := s.LinkChat(ctx, NetworkSMS, "5", false)
	require.NoError(t, err)
	require.NoError(t, s.MergePersons(ctx, person, other))
	require.NoError(t, s.Pin(ctx, ChatRef{Network: "messenger", ChatID: "c1"}, true))
	require.NoError(t, s.Pin(ctx, ChatRef{Network: NetworkSMS, ChatID: "7"}, true))

	app, err := s.ExportApp(ctx)
	require.NoError(t, err)
	require.Len(t, app.Links, 1)
	require.Equal(t, "messenger", app.Links[0].Network)
	require.Equal(t, []ChatRef{{Network: "messenger", ChatID: "c1"}}, app.Pins)
}

func TestARestoreLeavesOutSMSEntriesOfAnOlderBackup(t *testing.T) {
	s := open(t)
	sms := ChatRef{Network: NetworkSMS, ChatID: "5"}
	_, err := s.ImportApp(ctx, ImportApp{
		Chats:  []ChatRow{{ID: "c1", Name: "Anna", Network: "messenger"}},
		Groups: []LinkGroup{{Chats: []ChatRef{{Network: "messenger", ChatID: "c1"}, sms}, PicNetwork: NetworkSMS, PicChat: "5"}},
		Pins:   []ChatRef{sms},
	})
	require.NoError(t, err)
	require.False(t, hasPerson(t, s, "5"))
	o, err := s.Organise(ctx)
	require.NoError(t, err)
	require.Empty(t, o.Pinned)
}
