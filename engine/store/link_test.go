package store

import (
	"testing"

	"github.com/stretchr/testify/require"
)

func personOf(t *testing.T, s *Store, network, chatID string) (int64, bool) {
	t.Helper()
	id, found, err := s.Person(ctx, network, chatID)
	require.NoError(t, err)
	return id, found
}

func TestLinkChatMakesOnePersonPerChat(t *testing.T) {
	s := open(t)
	first, err := s.LinkChat(ctx, "telegram", "1", false)
	require.NoError(t, err)
	again, err := s.LinkChat(ctx, "telegram", "1", false)
	require.NoError(t, err)
	require.Equal(t, first, again)
	require.NotZero(t, first)
	id, found := personOf(t, s, "telegram", "1")
	require.True(t, found)
	require.Equal(t, first, id)
	require.Equal(t, 1, count(t, s, "um_person"))
}

func TestLinkedGroupHasNoPerson(t *testing.T) {
	s := open(t)
	id, err := s.LinkChat(ctx, "telegram", "-100", true)
	require.NoError(t, err)
	require.Zero(t, id)
	_, found := personOf(t, s, "telegram", "-100")
	require.False(t, found)
	require.Zero(t, count(t, s, "um_person"))
}

func TestSameChatIDOnTwoNetworksAreTwoPeople(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "1"}))
	telegram, err := s.LinkChat(ctx, "telegram", "1", false)
	require.NoError(t, err)
	messenger, found := personOf(t, s, NetworkMessenger, "1")
	require.True(t, found)
	require.NotEqual(t, messenger, telegram)
	require.Equal(t, 2, count(t, s, "um_person"))
}

func TestUnlinkRemovesOrphanPerson(t *testing.T) {
	s := open(t)
	person, err := s.LinkChat(ctx, "telegram", "1", false)
	require.NoError(t, err)
	// A second identity of the same person, as linking by hand will make.
	_, err = s.DB().Exec(ctx, "INSERT INTO um_person_chat (network, chat_id, person_id) VALUES ('whatsapp', 'w1', $1)", person)
	require.NoError(t, err)
	require.NoError(t, s.UnlinkChat(ctx, "telegram", "1"))
	_, found := personOf(t, s, "telegram", "1")
	require.False(t, found)
	require.Equal(t, 1, count(t, s, "um_person"), "the other identity keeps the person")

	require.NoError(t, s.UnlinkChat(ctx, "whatsapp", "w1"))
	require.Zero(t, count(t, s, "um_person"))
	require.NoError(t, s.UnlinkChat(ctx, "telegram", "never-linked"))
}

func TestMessengerChatsAreUntouched(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "m1"}))
	_, err := s.LinkChat(ctx, "telegram", "1", false)
	require.NoError(t, err)
	require.NoError(t, s.UnlinkChat(ctx, "telegram", "1"))
	require.True(t, hasPerson(t, s, "m1"))
	require.Equal(t, 1, count(t, s, "um_person"))
}

func TestLinkingAChatThatBecameAGroupDropsItsPerson(t *testing.T) {
	s := open(t)
	_, err := s.LinkChat(ctx, "telegram", "5", false)
	require.NoError(t, err)
	_, err = s.LinkChat(ctx, "telegram", "5", true)
	require.NoError(t, err)
	_, found := personOf(t, s, "telegram", "5")
	require.False(t, found)
	require.Zero(t, count(t, s, "um_person"))
}
