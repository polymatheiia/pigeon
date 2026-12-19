package store

import (
	"fmt"
	"path/filepath"
	"strings"
	"sync"
	"testing"

	"github.com/stretchr/testify/require"
)

var (
	anna    = ChatRef{"telegram", "t1"}
	annaWA  = ChatRef{"whatsapp", "w1"}
	annaMsg = ChatRef{NetworkMessenger, "m1"}
	team    = ChatRef{"telegram", "g1"}
)

// linked makes the chats one person's and returns the person.
func linked(t *testing.T, s *Store, chats ...ChatRef) int64 {
	t.Helper()
	var first int64
	for i, c := range chats {
		id, err := s.LinkChat(ctx, c.Network, c.ChatID, false)
		require.NoError(t, err)
		if i == 0 {
			first = id
		} else {
			require.NoError(t, s.MergePersons(ctx, first, id))
		}
	}
	return first
}

func state(t *testing.T, s *Store) Organise {
	t.Helper()
	o, err := s.Organise(ctx)
	require.NoError(t, err)
	return o
}

func TestPinAndUnpin(t *testing.T) {
	s := open(t)
	require.NoError(t, s.Pin(ctx, anna, true))
	require.NoError(t, s.Pin(ctx, anna, true), "pinning twice is fine")
	require.Equal(t, []ChatRef{anna}, state(t, s).Pinned)
	require.NoError(t, s.Pin(ctx, anna, false))
	require.Empty(t, state(t, s).Pinned)
}

func TestPinAPersonPinsEveryNetworkOfThem(t *testing.T) {
	s := open(t)
	linked(t, s, anna, annaWA)
	require.NoError(t, s.Pin(ctx, annaWA, true))
	require.ElementsMatch(t, []ChatRef{anna, annaWA}, state(t, s).Pinned)
	require.NoError(t, s.Pin(ctx, anna, false))
	require.Empty(t, state(t, s).Pinned)
}

func TestPinAGroupIsOneChat(t *testing.T) {
	s := open(t)
	_, err := s.LinkChat(ctx, team.Network, team.ChatID, true)
	require.NoError(t, err)
	require.NoError(t, s.Pin(ctx, team, true))
	require.Equal(t, []ChatRef{team}, state(t, s).Pinned)
}

func TestLinkingKeepsAPinOnTheWholePerson(t *testing.T) {
	s := open(t)
	a, err := s.LinkChat(ctx, anna.Network, anna.ChatID, false)
	require.NoError(t, err)
	b, err := s.LinkChat(ctx, annaWA.Network, annaWA.ChatID, false)
	require.NoError(t, err)
	require.NoError(t, s.Pin(ctx, anna, true))
	require.NoError(t, s.MergePersons(ctx, a, b))
	require.ElementsMatch(t, []ChatRef{anna, annaWA}, state(t, s).Pinned)
}

func TestSplitKeepsEachChatsPinAndSnooze(t *testing.T) {
	s := open(t)
	linked(t, s, anna, annaWA)
	require.NoError(t, s.Pin(ctx, anna, true))
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	_, err := s.SplitChat(ctx, annaWA.Network, annaWA.ChatID)
	require.NoError(t, err)
	require.ElementsMatch(t, []ChatRef{anna, annaWA}, state(t, s).Pinned)
	require.Len(t, state(t, s).Snoozed, 2)
	require.NoError(t, s.Pin(ctx, annaWA, false))
	require.Equal(t, []ChatRef{anna}, state(t, s).Pinned, "now they are two people")
}

func TestSnoozeCoversAllNetworksAndUnsnoozeClearsThem(t *testing.T) {
	s := open(t)
	linked(t, s, anna, annaWA, annaMsg)
	require.NoError(t, s.Snooze(ctx, annaWA, 5000))
	got := state(t, s).Snoozed
	require.Len(t, got, 3)
	for _, sn := range got {
		require.Equal(t, int64(5000), sn.UntilMS)
		require.False(t, sn.Woken)
	}
	require.NoError(t, s.Unsnooze(ctx, anna))
	require.Empty(t, state(t, s).Snoozed)
}

func TestSnoozeAgainMovesTheTime(t *testing.T) {
	s := open(t)
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	require.NoError(t, s.Snooze(ctx, anna, 9000))
	got := state(t, s).Snoozed
	require.Len(t, got, 1)
	require.Equal(t, int64(9000), got[0].UntilMS)
}

func TestWakeDueRemindsOnceEvenWithNothingNew(t *testing.T) {
	s := open(t)
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	require.NoError(t, s.Snooze(ctx, team, 8000))
	due, err := s.WakeDue(ctx, 4999)
	require.NoError(t, err)
	require.Empty(t, due)
	due, err = s.WakeDue(ctx, 5000)
	require.NoError(t, err)
	require.Equal(t, []ChatRef{anna}, due)
	got := state(t, s).Snoozed
	require.Len(t, got, 2)
	require.True(t, got[0].Woken, "it stays, woken, until the owner opens it")
	// until the reminder is shown it is asked for again: a crash must not lose it
	due, err = s.WakeDue(ctx, 5001)
	require.NoError(t, err)
	require.Equal(t, []ChatRef{anna}, due)
	require.NoError(t, s.MarkReminded(ctx, anna))
	due, err = s.WakeDue(ctx, 6000)
	require.NoError(t, err)
	require.Empty(t, due)
	due, err = s.WakeDue(ctx, 9000)
	require.NoError(t, err)
	require.Equal(t, []ChatRef{team}, due)
}

func TestOnePersonOnNetworksRemindsOnce(t *testing.T) {
	s := open(t)
	linked(t, s, anna, annaWA)
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	due, err := s.WakeDue(ctx, 6000)
	require.NoError(t, err)
	require.Len(t, due, 1)
	require.NoError(t, s.MarkReminded(ctx, due[0]))
	due, err = s.WakeDue(ctx, 7000)
	require.NoError(t, err)
	require.Empty(t, due)
}

func TestWakeAfterARestartStillReminds(t *testing.T) {
	path := t.TempDir() + "/um.db"
	s := openAt(t, path)
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	require.NoError(t, s.DB().RawDB.Close())
	s = openAt(t, path)
	due, err := s.WakeDue(ctx, 1_000_000)
	require.NoError(t, err)
	require.Equal(t, []ChatRef{anna}, due, "the phone was off when it was due")
}

func TestNextSnoozeDue(t *testing.T) {
	s := open(t)
	_, found, err := s.NextSnoozeMS(ctx)
	require.NoError(t, err)
	require.False(t, found)
	require.NoError(t, s.Snooze(ctx, anna, 9000))
	require.NoError(t, s.Snooze(ctx, team, 5000))
	next, found, err := s.NextSnoozeMS(ctx)
	require.NoError(t, err)
	require.True(t, found)
	require.Equal(t, int64(5000), next)
	_, err = s.WakeDue(ctx, 5000)
	require.NoError(t, err)
	next, _, err = s.NextSnoozeMS(ctx)
	require.NoError(t, err)
	require.Equal(t, int64(9000), next, "a woken one is not waited for")
}

func TestDeletingAChatForgetsItsPinAndSnooze(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "m1", Name: "Anna"}))
	require.NoError(t, s.Pin(ctx, annaMsg, true))
	require.NoError(t, s.Snooze(ctx, annaMsg, 5000))
	_, err := s.DeleteChat(ctx, "m1")
	require.NoError(t, err)
	require.Empty(t, state(t, s).Pinned)
	require.Empty(t, state(t, s).Snoozed)
}

func TestUnlinkingDropsTheChatsOrganisingOnlyWithTheChat(t *testing.T) {
	s := open(t)
	linked(t, s, anna, annaWA)
	require.NoError(t, s.Pin(ctx, anna, true))
	require.NoError(t, s.UnlinkChat(ctx, annaWA.Network, annaWA.ChatID))
	require.ElementsMatch(t, []ChatRef{anna, annaWA}, state(t, s).Pinned, "unlinking is not deleting")
}

func TestSnoozingAgainAfterTheReminderRemindsAgain(t *testing.T) {
	s := open(t)
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	_, err := s.WakeDue(ctx, 5000)
	require.NoError(t, err)
	require.NoError(t, s.MarkReminded(ctx, anna))
	require.NoError(t, s.Snooze(ctx, anna, 8000))
	due, err := s.WakeDue(ctx, 6000)
	require.NoError(t, err)
	require.Empty(t, due, "snoozed again, not woken")
	due, err = s.WakeDue(ctx, 8000)
	require.NoError(t, err)
	require.Equal(t, []ChatRef{anna}, due)
}

// rows counts the rows of a pin or snooze table, by person ("um_pin_person") or by chat ("um_pin").
func rows(t *testing.T, s *Store, table string) int {
	t.Helper()
	return count(t, s, table)
}

func TestAPersonsPinAndSnoozeAreOneRowEach(t *testing.T) {
	s := open(t)
	linked(t, s, anna, annaWA, annaMsg)
	require.NoError(t, s.Pin(ctx, annaWA, true))
	require.NoError(t, s.Snooze(ctx, annaWA, 5000))
	require.Equal(t, 1, rows(t, s, "um_pin_person"))
	require.Equal(t, 1, rows(t, s, "um_snooze_person"))
	require.Zero(t, rows(t, s, "um_pin"))
	require.Zero(t, rows(t, s, "um_snooze"))
	require.Len(t, state(t, s).Pinned, 3, "the app is still told of every chat of the person")
}

func TestARemovedLastLinkLeavesNoPinOrSnoozeBehind(t *testing.T) {
	s := open(t)
	linked(t, s, anna)
	require.NoError(t, s.Pin(ctx, anna, true))
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	require.NoError(t, s.UnlinkChat(ctx, anna.Network, anna.ChatID))
	require.Zero(t, rows(t, s, "um_pin_person"))
	require.Zero(t, rows(t, s, "um_snooze_person"))
	require.Zero(t, rows(t, s, "um_pin"))
	require.Zero(t, rows(t, s, "um_snooze"))
	require.Empty(t, state(t, s).Pinned)
	require.Empty(t, state(t, s).Snoozed)
}

func TestDeletingMessengersLastChatOfAPersonLeavesNoOrphan(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "m1", Name: "Anna"}))
	require.NoError(t, s.Pin(ctx, annaMsg, true))
	require.NoError(t, s.Snooze(ctx, annaMsg, 5000))
	_, err := s.DeleteChat(ctx, "m1")
	require.NoError(t, err)
	for _, table := range []string{"um_pin_person", "um_snooze_person", "um_pin", "um_snooze"} {
		require.Zero(t, rows(t, s, table), table)
	}
}

func TestDeletingOneChatOfAPersonKeepsThePersonsPin(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "m1", Name: "Anna"}))
	linked(t, s, annaMsg, anna)
	require.NoError(t, s.Pin(ctx, anna, true))
	_, err := s.DeleteChat(ctx, "m1")
	require.NoError(t, err)
	require.Equal(t, []ChatRef{anna}, state(t, s).Pinned)
}

func TestAGroupKeepsItsChatKey(t *testing.T) {
	s := open(t)
	_, err := s.LinkChat(ctx, team.Network, team.ChatID, true)
	require.NoError(t, err)
	require.NoError(t, s.Pin(ctx, team, true))
	require.NoError(t, s.Snooze(ctx, team, 5000))
	require.Equal(t, 1, rows(t, s, "um_pin"))
	require.Equal(t, 1, rows(t, s, "um_snooze"))
	require.Zero(t, rows(t, s, "um_pin_person"))
	require.Zero(t, rows(t, s, "um_snooze_person"))
	require.Equal(t, []ChatRef{team}, state(t, s).Pinned)
	require.NoError(t, s.Unsnooze(ctx, team))
	require.Zero(t, rows(t, s, "um_snooze"))
}

func TestASplitChatStaysPinnedAndSnoozedWithAPersonOfItsOwn(t *testing.T) {
	s := open(t)
	linked(t, s, anna, annaWA)
	require.NoError(t, s.Pin(ctx, anna, true))
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	_, err := s.SplitChat(ctx, annaWA.Network, annaWA.ChatID)
	require.NoError(t, err)
	require.Equal(t, 2, rows(t, s, "um_pin_person"), "one pin for each of the two persons now")
	require.Equal(t, 2, rows(t, s, "um_snooze_person"))
	require.Zero(t, rows(t, s, "um_pin"))
	require.NoError(t, s.Pin(ctx, annaWA, false))
	require.Equal(t, []ChatRef{anna}, state(t, s).Pinned)
	require.Len(t, state(t, s).Snoozed, 2, "unpinning one does not unsnooze it")
}

func TestAChatUnlinkedFromAPersonWithOthersKeepsItsPinAndSnooze(t *testing.T) {
	s := open(t)
	linked(t, s, anna, annaWA)
	require.NoError(t, s.Pin(ctx, anna, true))
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	require.NoError(t, s.UnlinkChat(ctx, annaWA.Network, annaWA.ChatID))
	require.Equal(t, 1, rows(t, s, "um_pin"), "it has no person now: its own key")
	require.Equal(t, 1, rows(t, s, "um_snooze"))
	require.ElementsMatch(t, []ChatRef{anna, annaWA}, state(t, s).Pinned)
	require.NoError(t, s.Pin(ctx, annaWA, false))
	require.Equal(t, []ChatRef{anna}, state(t, s).Pinned)
}

func TestAChatThatBecomesAGroupKeepsItsPinUnderItsChatKey(t *testing.T) {
	s := open(t)
	linked(t, s, anna)
	require.NoError(t, s.Pin(ctx, anna, true))
	_, err := s.LinkChat(ctx, anna.Network, anna.ChatID, true)
	require.NoError(t, err)
	require.Equal(t, []ChatRef{anna}, state(t, s).Pinned)
	require.Equal(t, 1, rows(t, s, "um_pin"))
	require.Zero(t, rows(t, s, "um_pin_person"))
}

func TestAChatPinnedBeforeItHadAPersonFoldsIntoThePerson(t *testing.T) {
	s := open(t)
	require.NoError(t, s.Pin(ctx, anna, true))
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	_, err := s.LinkChat(ctx, anna.Network, anna.ChatID, false)
	require.NoError(t, err)
	require.Zero(t, rows(t, s, "um_pin"))
	require.Zero(t, rows(t, s, "um_snooze"))
	require.Equal(t, 1, rows(t, s, "um_pin_person"))
	require.Equal(t, 1, rows(t, s, "um_snooze_person"))
	require.Equal(t, []ChatRef{anna}, state(t, s).Pinned)
	require.Equal(t, int64(5000), state(t, s).Snoozed[0].UntilMS)
}

func TestMergingTwoPinnedPersonsKeepsOnePinAndTheLaterSnoozeWithItsState(t *testing.T) {
	s := open(t)
	a := linked(t, s, anna)
	b := linked(t, s, annaWA)
	require.NoError(t, s.Pin(ctx, anna, true))
	require.NoError(t, s.Pin(ctx, annaWA, true))
	require.NoError(t, s.Snooze(ctx, anna, 9000))
	require.NoError(t, s.Snooze(ctx, annaWA, 5000))
	_, err := s.WakeDue(ctx, 6000)
	require.NoError(t, err)
	require.NoError(t, s.MergePersons(ctx, a, b))
	require.Equal(t, 1, rows(t, s, "um_pin_person"))
	require.Equal(t, 1, rows(t, s, "um_snooze_person"))
	got := state(t, s).Snoozed
	require.Len(t, got, 2)
	require.Equal(t, int64(9000), got[0].UntilMS)
	require.False(t, got[0].Woken, "the later snooze, as it was")
}

func TestOrganisingByPersonIsNotLostByMergingAnUnpinnedPersonIn(t *testing.T) {
	s := open(t)
	a := linked(t, s, anna)
	b := linked(t, s, annaWA)
	require.NoError(t, s.Pin(ctx, annaWA, true))
	require.NoError(t, s.MergePersons(ctx, a, b))
	require.ElementsMatch(t, []ChatRef{anna, annaWA}, state(t, s).Pinned)
}

func TestOrganiseByPersonAnswersWithPersonsAndChatKeys(t *testing.T) {
	s := open(t)
	a := linked(t, s, anna, annaWA)
	require.NoError(t, s.Pin(ctx, anna, true))
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	require.NoError(t, s.Pin(ctx, team, true))
	got, err := s.OrganiseByPerson(ctx)
	require.NoError(t, err)
	require.Equal(t, []int64{a}, got.PinnedPeople)
	require.Equal(t, []PersonSnooze{{PersonID: a, UntilMS: 5000}}, got.SnoozedPeople)
	require.Equal(t, []ChatRef{team}, got.Pinned, "chat keys only for chats with no person")
	require.Empty(t, got.Snoozed)
}

func TestWakeDueRemindsAPersonOnceByOneOfTheirChats(t *testing.T) {
	s := open(t)
	linked(t, s, annaWA, anna)
	require.NoError(t, s.Snooze(ctx, anna, 5000))
	due, err := s.WakeDue(ctx, 5000)
	require.NoError(t, err)
	require.Equal(t, []ChatRef{anna}, due, "the first chat of the person in network order")
	require.NoError(t, s.MarkReminded(ctx, annaWA))
	due, err = s.WakeDue(ctx, 6000)
	require.NoError(t, err)
	require.Empty(t, due)
}

// The version 13 store kept pins and snoozes by chat.
func TestUpgradeFromVersion13FoldsChatPinsAndSnoozesIntoTheirPerson(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	db := openOld(t, path, "testdata/v13")
	_, err := db.Exec(ctx, `
		INSERT INTO um_person (id) VALUES (3), (7), (9);
		INSERT INTO um_person_chat (network, chat_id, person_id) VALUES
			('telegram', 't1', 3), ('whatsapp1', 'w1', 3), ('messenger', 'm1', 3),
			('telegram', 't2', 7), ('whatsapp1', 'w2', 7), ('telegram', 't3', 9);
		INSERT INTO um_pin (network, chat_id) VALUES ('telegram', 't1'), ('messenger', 'm1'), ('telegram', 't3'), ('telegram', 'group');
		INSERT INTO um_snooze (network, chat_id, until_ms, woken, reminded) VALUES
			('telegram', 't1', 5000, true, true), ('whatsapp1', 'w1', 8000, false, false),
			('telegram', 't2', 4000, true, false), ('whatsapp1', 'w2', 4000, true, false),
			('telegram', 'group', 100, true, true), ('telegram', 'stray', 200, false, false)`)
	require.NoError(t, err)
	require.NoError(t, db.Close())

	s := openAt(t, path)
	got, err := s.OrganiseByPerson(ctx)
	require.NoError(t, err)
	require.Equal(t, []int64{3, 9}, got.PinnedPeople, "a person is pinned if any chat of it was, once")
	require.Equal(t, []PersonSnooze{{PersonID: 7, UntilMS: 4000, Woken: true}, {PersonID: 3, UntilMS: 8000}}, got.SnoozedPeople,
		"the latest time of the person's chats, with the state of that row")
	require.Equal(t, []ChatRef{{"telegram", "group"}}, got.Pinned, "a chat with no person keeps its key")
	require.Equal(t, []Snooze{{Network: "telegram", ChatID: "group", UntilMS: 100, Woken: true}, {Network: "telegram", ChatID: "stray", UntilMS: 200}}, got.Snoozed)
	require.Equal(t, 1, rows(t, s, "um_pin"), "no chat of a person keeps a row")
	require.Equal(t, 2, rows(t, s, "um_snooze"))
	var reminded bool
	require.NoError(t, s.DB().QueryRow(ctx, "SELECT reminded FROM um_snooze_person WHERE person_id = 7").Scan(&reminded))
	require.False(t, reminded)
	require.Len(t, state(t, s).Pinned, 4+1, "the app still sees each chat: t1 w1 m1 t3 and the group")
}

// schema lists the tables and indexes of a database, as SQLite keeps them.
func schema(t *testing.T, s *Store) map[string]string {
	t.Helper()
	rows, err := s.DB().Query(ctx, "SELECT name, sql FROM sqlite_master WHERE name LIKE 'um_%' AND sql IS NOT NULL")
	require.NoError(t, err)
	defer rows.Close()
	out := map[string]string{}
	for rows.Next() {
		var name, sql string
		require.NoError(t, rows.Scan(&name, &sql))
		out[name] = strings.Join(strings.Fields(sql), " ")
	}
	return out
}

func TestUpgradingFromVersion13GivesTheSchemaOfANewStore(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	require.NoError(t, openOld(t, path, "testdata/v13").Close())
	require.Equal(t, schema(t, open(t)), schema(t, openAt(t, path)))
}

func TestAMessengerChatThatBecomesAGroupKeepsItsPin(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "m1", Name: "Anna"}))
	require.NoError(t, s.Pin(ctx, annaMsg, true))
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "m1", Name: "Anna", IsGroup: true}))
	require.Equal(t, []ChatRef{annaMsg}, state(t, s).Pinned)
	require.Equal(t, 1, rows(t, s, "um_pin"))
	require.Zero(t, rows(t, s, "um_pin_person"))
}

// A pin written while the chat is being linked must not stay under the chat's own key.
func TestPinAndLinkAtOnceLeaveNoChatKeyedRowOnALinkedChat(t *testing.T) {
	s := open(t)
	for i := 0; i < 300; i++ {
		id := fmt.Sprintf("c%d", i)
		require.NoError(t, s.UpsertChat(ctx, Chat{ID: id, Name: id, Network: NetworkMessenger}))
		ref := ChatRef{Network: NetworkMessenger, ChatID: id}
		var wg sync.WaitGroup
		wg.Add(2)
		go func() { defer wg.Done(); _ = s.Pin(ctx, ref, true) }()
		go func() { defer wg.Done(); _, _ = s.LinkChat(ctx, NetworkMessenger, id, false) }()
		wg.Wait()
		_, linked, err := s.Person(ctx, NetworkMessenger, id)
		require.NoError(t, err)
		if !linked {
			continue
		}
		var n int
		require.NoError(t, s.DB().QueryRow(ctx, "SELECT COUNT(*) FROM um_pin WHERE chat_id = $1", id).Scan(&n))
		require.Zero(t, n, "chat %s: a pin kept under the chat's key after it was linked", id)
	}
}
