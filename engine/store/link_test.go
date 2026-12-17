package store

import (
	"path/filepath"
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

func linkedPair(t *testing.T, s *Store) (messenger, telegram int64) {
	t.Helper()
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "m1", Name: "Anna"}))
	messenger, found := personOf(t, s, NetworkMessenger, "m1")
	require.True(t, found)
	telegram, err := s.LinkChat(ctx, "telegram", "t1", false)
	require.NoError(t, err)
	return messenger, telegram
}

func TestMergePersonsPutsBothChatsOnOnePerson(t *testing.T) {
	s := open(t)
	messenger, telegram := linkedPair(t, s)
	require.NoError(t, s.MergePersons(ctx, messenger, telegram))

	id, found := personOf(t, s, "telegram", "t1")
	require.True(t, found)
	require.Equal(t, messenger, id)
	chats, err := s.PersonChats(ctx, messenger)
	require.NoError(t, err)
	require.ElementsMatch(t, []ChatRef{{NetworkMessenger, "m1"}, {"telegram", "t1"}}, chats)
	require.Equal(t, 1, count(t, s, "um_person"), "the person that was absorbed is gone")
}

func TestMergePersonsMovesEveryChatOfTheAbsorbedPerson(t *testing.T) {
	s := open(t)
	messenger, telegram := linkedPair(t, s)
	_, err := s.DB().Exec(ctx, "INSERT INTO um_person_chat (network, chat_id, person_id) VALUES ('whatsapp', 'w1', $1)", telegram)
	require.NoError(t, err)
	require.NoError(t, s.MergePersons(ctx, messenger, telegram))
	chats, err := s.PersonChats(ctx, messenger)
	require.NoError(t, err)
	require.Len(t, chats, 3)
}

func TestMergePersonsRefusesAPersonThatIsGone(t *testing.T) {
	s := open(t)
	messenger, _ := linkedPair(t, s)
	require.ErrorIs(t, s.MergePersons(ctx, messenger, 9999), ErrNoPerson)
	require.ErrorIs(t, s.MergePersons(ctx, 9999, messenger), ErrNoPerson)
	require.Equal(t, 2, count(t, s, "um_person"))
	require.NoError(t, s.MergePersons(ctx, messenger, messenger), "a person with themself changes nothing")
	require.Equal(t, 2, count(t, s, "um_person"))
}

func TestMergePersonsAcceptsARequest(t *testing.T) {
	s := open(t)
	messenger, telegram := linkedPair(t, s)
	require.NoError(t, s.SetRequest(ctx, "m1", true))
	require.NoError(t, s.MergePersons(ctx, telegram, messenger))
	require.False(t, chat(t, s, "m1").Request)
}

func TestMergePersonsKeepsEveryMessage(t *testing.T) {
	s := open(t)
	messenger, telegram := linkedPair(t, s)
	insert(t, s, Message{ID: "a", ChatID: "m1", TimestampMS: 1})
	insert(t, s, Message{ID: "b", ChatID: "t1", TimestampMS: 2})
	require.NoError(t, s.MergePersons(ctx, messenger, telegram))
	require.Len(t, messages(t, s, "m1"), 1)
	require.Len(t, messages(t, s, "t1"), 1)
}

func TestSplitChatGivesItAPersonOfItsOwnWithItsMessages(t *testing.T) {
	s := open(t)
	messenger, telegram := linkedPair(t, s)
	insert(t, s, Message{ID: "b", ChatID: "t1", TimestampMS: 2})
	require.NoError(t, s.MergePersons(ctx, messenger, telegram))

	split, err := s.SplitChat(ctx, "telegram", "t1")
	require.NoError(t, err)
	require.NotEqual(t, messenger, split)
	id, found := personOf(t, s, "telegram", "t1")
	require.True(t, found)
	require.Equal(t, split, id)
	id, _ = personOf(t, s, NetworkMessenger, "m1")
	require.Equal(t, messenger, id)
	require.Equal(t, 2, count(t, s, "um_person"))
	require.Len(t, messages(t, s, "t1"), 1)
}

func TestSplitChatThatIsAloneChangesNothing(t *testing.T) {
	s := open(t)
	_, telegram := linkedPair(t, s)
	split, err := s.SplitChat(ctx, "telegram", "t1")
	require.NoError(t, err)
	require.Equal(t, telegram, split)
	require.Equal(t, 2, count(t, s, "um_person"))
	split, err = s.SplitChat(ctx, "telegram", "never")
	require.NoError(t, err)
	require.Zero(t, split)
}

func TestPersonIDIsNeverGivenAgain(t *testing.T) {
	s := open(t)
	first, err := s.LinkChat(ctx, "telegram", "1", false)
	require.NoError(t, err)
	require.NoError(t, s.UnlinkChat(ctx, "telegram", "1"))
	second, err := s.LinkChat(ctx, "telegram", "2", false)
	require.NoError(t, err)
	require.Greater(t, second, first)
}

func TestUpgradeFromVersion3KeepsLinksAndNeverReusesAnID(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	db := openOld(t, path, "testdata/v2")
	_, err := db.Exec(ctx, `
		INSERT INTO um_person (id) VALUES (3), (7);
		INSERT INTO um_person_chat (network, chat_id, person_id) VALUES ('telegram', 't1', 3), ('whatsapp1', 'w1', 7), ('instagram', 'i1', 7)`)
	require.NoError(t, err)
	require.NoError(t, db.Close())

	s := openAt(t, path)
	for network, want := range map[string]int64{"telegram": 3, "whatsapp1": 7, "instagram": 7} {
		chat := map[string]string{"telegram": "t1", "whatsapp1": "w1", "instagram": "i1"}[network]
		id, found := personOf(t, s, network, chat)
		require.True(t, found, network)
		require.Equal(t, want, id, network)
	}
	require.NoError(t, s.UnlinkChat(ctx, "whatsapp1", "w1"))
	require.NoError(t, s.UnlinkChat(ctx, "instagram", "i1"))
	next, err := s.LinkChat(ctx, "telegram", "t2", false)
	require.NoError(t, err)
	require.Equal(t, int64(8), next, "7 was used before")
	_, err = s.DB().Exec(ctx, "INSERT INTO um_person_chat (network, chat_id, person_id) VALUES ('x', 'y', 999)")
	require.Error(t, err, "the link still needs its person")
}

func TestDismissedPairIsTheSameInEitherOrder(t *testing.T) {
	s := open(t)
	a, b := ChatRef{"telegram", "1"}, ChatRef{"whatsapp1", "2"}
	require.NoError(t, s.DismissLink(ctx, b, a))
	require.NoError(t, s.DismissLink(ctx, a, b))
	got, err := s.DismissedLinks(ctx)
	require.NoError(t, err)
	require.Len(t, got, 1)
	require.True(t, IsDismissed(got, a, b))
	require.True(t, IsDismissed(got, b, a))
	require.False(t, IsDismissed(got, a, ChatRef{"whatsapp1", "3"}))
}

func TestPersonNameAndPictureChoiceSurviveAndMergeKeepsTheKeptOnes(t *testing.T) {
	s := open(t)
	messenger, telegram := linkedPair(t, s)
	require.NoError(t, s.SetPersonName(ctx, telegram, "Ania"))
	require.NoError(t, s.SetPersonPicture(ctx, telegram, ChatRef{"telegram", "t1"}))
	profiles, err := s.PersonProfiles(ctx)
	require.NoError(t, err)
	require.Equal(t, map[int64]PersonProfile{telegram: {"Ania", ChatRef{"telegram", "t1"}}}, profiles)

	require.NoError(t, s.MergePersons(ctx, messenger, telegram))
	profiles, err = s.PersonProfiles(ctx)
	require.NoError(t, err)
	require.Equal(t, PersonProfile{"Ania", ChatRef{"telegram", "t1"}}, profiles[messenger], "an empty choice takes the other's")

	require.NoError(t, s.SetPersonName(ctx, messenger, "Anna K"))
	other, err := s.LinkChat(ctx, "whatsapp1", "w1", false)
	require.NoError(t, err)
	require.NoError(t, s.SetPersonName(ctx, other, "Wrong"))
	require.NoError(t, s.MergePersons(ctx, messenger, other))
	profiles, _ = s.PersonProfiles(ctx)
	require.Equal(t, "Anna K", profiles[messenger].Name, "the kept person's own choice wins")

	require.NoError(t, s.SetPersonName(ctx, messenger, ""))
	require.NoError(t, s.SetPersonPicture(ctx, messenger, ChatRef{}))
	profiles, _ = s.PersonProfiles(ctx)
	require.Empty(t, profiles)
	require.ErrorIs(t, s.SetPersonName(ctx, 9999, "x"), ErrNoPerson)
}
