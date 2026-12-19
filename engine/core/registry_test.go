package core

import (
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"

	"unifiedmessenger/engine/store"
)

// threeNetworks is the inbox of an owner on Messenger plus three networks the
// app keeps itself, as the app reports them: every answer about rows, order,
// links and suggestions must follow from these chats and the owner's links.
func threeNetworks(t *testing.T) (e *Engine, chats []Member, anna int64) {
	t.Helper()
	e, _, c := twoDirectChats(t)
	require.NoError(t, e.MarkRead(ctx, c["anna"].ID))
	require.NoError(t, e.MarkRead(ctx, c["anna2"].ID))
	chats = []Member{
		telegramChat(t, e, "t1", Member{Name: "Anna K", Phone: "+48 600 100 200", Preview: "tg", LastActivityMS: 4_000_000_000_005}),
		linkedExternal(t, e, "whatsapp1", "w1", Member{Name: "Ania", Phone: "48600100200", Preview: "wa", LastActivityMS: 4_000_000_000_001, LastIncomingMS: 4_000_000_000_001}),
		linkedExternal(t, e, "instagram", "i1", Member{Name: "Zed Zed", Preview: "ig", LastActivityMS: 4_000_000_000_002}),
		linkedExternal(t, e, "telegram", "t2", Member{Name: "Zed  zed", Preview: "tg2", LastActivityMS: 1}),
		{Network: "telegram", ChatID: "-100", Name: "Team", Preview: "group", LastActivityMS: 4_000_000_000_003, IsGroup: true},
	}
	// The owner links Anna's Messenger chat with her Telegram and WhatsApp chats.
	require.NoError(t, e.LinkChats(ctx, ref(c["anna"]), chats[0].ref()))
	require.NoError(t, e.LinkChats(ctx, ref(c["anna"]), chats[1].ref()))
	return e, chats, personOf(t, e, c["anna"])
}

func TestThreeNetworksGiveOneOrderedInbox(t *testing.T) {
	e, chats, anna := threeNetworks(t)
	rows := people(t, e, chats...)

	var seen []string
	for _, r := range rows {
		seen = append(seen, r.Preview)
	}
	// Newest first: Anna (her newest chat is Telegram), the group, Zed on Instagram, anna2, Zed on Telegram.
	require.Equal(t, []string{"tg", "group", "ig", "hi from anna2", "tg2"}, seen)

	row := rowFor(t, rows, anna)
	require.Len(t, row.Members, 3, "Messenger, Telegram and WhatsApp are one person")
	require.Equal(t, "telegram", row.Members[0].Network, "members newest first")
	require.Zero(t, rows[1].PersonID, "a group has no person")
}

func TestThreeNetworksSuggestOnlyWhatIsNotLinked(t *testing.T) {
	e, chats, _ := threeNetworks(t)
	got := suggestions(t, e, chats...)
	// Anna's phone is on two networks but they are one person already. Zed's name is on
	// Instagram and Telegram, two people.
	require.Len(t, got, 1)
	require.Equal(t, "name", got[0].Reason)
	require.ElementsMatch(t, []string{"i1", "t2"}, []string{got[0].A.ChatID, got[0].B.ChatID})
}

func TestThreeNetworksReplyToTheNetworkTheyWroteOnLast(t *testing.T) {
	e, chats, anna := threeNetworks(t)
	got := targets(t, e, anna, chats...)
	require.Equal(t, store.ChatRef{Network: "whatsapp1", ChatID: "w1"}, got.Default, "the chat they wrote on last, not the busiest")
	require.Len(t, got.Choices, 3)
	require.NoError(t, e.CheckReplyTarget(ctx, anna, chats[0].ref()))
	require.ErrorIs(t, e.CheckReplyTarget(ctx, anna, chats[2].ref()), ErrNotTheirChat)
}

// registryOnly is a registry with no Messenger engine behind it: only a store, and
// the networks that tell it what changed.
func registryOnly(t *testing.T) (*Registry, *store.Store) {
	t.Helper()
	db, err := store.OpenDB(filepath.Join(t.TempDir(), "um.db"), make([]byte, 32))
	require.NoError(t, err)
	t.Cleanup(func() { _ = db.Close() })
	st, err := store.Open(ctx, db)
	require.NoError(t, err)
	return NewRegistry(st, nil), st
}

func told(t *testing.T, r *Registry, network string, chats ...Member) {
	t.Helper()
	for i := range chats {
		chats[i].Network = network
	}
	require.NoError(t, r.NetworkChanged(ctx, network, chats))
}

func TestRegistryAloneGivesRowsOrderLinksAndSuggestions(t *testing.T) {
	r, _ := registryOnly(t)
	told(t, r, "telegram",
		Member{ChatID: "t1", Name: "Anna", Phone: "+48 1", LastActivityMS: 30},
		Member{ChatID: "-1", Name: "Team", IsGroup: true, LastActivityMS: 40})
	told(t, r, "whatsapp1", Member{ChatID: "w1", Name: "Ania", Phone: "48 1", LastActivityMS: 20})
	told(t, r, "instagram", Member{ChatID: "i1", Name: "Zed", LastActivityMS: 10})

	rows, err := r.Rows(ctx)
	require.NoError(t, err)
	var names []string
	for _, row := range rows {
		names = append(names, row.Name)
	}
	require.Equal(t, []string{"Team", "Anna", "Ania", "Zed"}, names, "newest first, from what the networks told")
	require.Zero(t, rows[0].PersonID)
	require.NotZero(t, rows[1].PersonID, "a chat is linked when the registry learns of it")

	got, err := r.Suggestions(ctx)
	require.NoError(t, err)
	require.Len(t, got, 1)
	require.Equal(t, "phone", got[0].Reason)

	require.NoError(t, r.st.MergePersons(ctx, rows[1].PersonID, rows[2].PersonID))
	targets, err := r.ReplyTargets(ctx, rows[1].PersonID)
	require.NoError(t, err)
	require.Len(t, targets.Choices, 2)
	require.NoError(t, r.CheckReplyTarget(ctx, rows[1].PersonID, store.ChatRef{Network: "whatsapp1", ChatID: "w1"}))
	require.ErrorIs(t, r.CheckReplyTarget(ctx, rows[1].PersonID, store.ChatRef{Network: "instagram", ChatID: "i1"}), ErrNotTheirChat)
}

func TestANetworkChangingLeavesTheOthersAsTheyWere(t *testing.T) {
	r, _ := registryOnly(t)
	told(t, r, "telegram", Member{ChatID: "t1", Name: "Anna", Preview: "old"})
	told(t, r, "whatsapp1", Member{ChatID: "w1", Name: "Bob"})
	told(t, r, "telegram", Member{ChatID: "t1", Name: "Anna", Preview: "new"})

	rows, err := r.Rows(ctx)
	require.NoError(t, err)
	require.Len(t, rows, 2)
	previews := map[string]string{}
	for _, row := range rows {
		previews[row.Name] = row.Preview
	}
	require.Equal(t, "new", previews["Anna"])
	require.Contains(t, previews, "Bob")

	told(t, r, "telegram")
	rows, err = r.Rows(ctx)
	require.NoError(t, err)
	require.Len(t, rows, 1, "a network that tells of no chats has none")
}

func TestAChatIsLinkedOnceAndAGroupNever(t *testing.T) {
	r, st := registryOnly(t)
	told(t, r, "telegram", Member{ChatID: "t1", Name: "Anna"}, Member{ChatID: "-1", Name: "Team", IsGroup: true})
	_, found, err := st.Person(ctx, "telegram", "t1")
	require.NoError(t, err)
	require.True(t, found)
	_, found, err = st.Person(ctx, "telegram", "-1")
	require.NoError(t, err)
	require.False(t, found)

	// The owner unlinks it; telling of it again does not link it back: that is done once.
	require.NoError(t, st.UnlinkChat(ctx, "telegram", "t1"))
	told(t, r, "telegram", Member{ChatID: "t1", Name: "Anna", Preview: "again"})
	_, found, err = st.Person(ctx, "telegram", "t1")
	require.NoError(t, err)
	require.False(t, found)
}

// The owner's unlinking is remembered in the store, so a restart does not give the chat a person again.
func TestAChatTheOwnerUnlinkedStaysUnlinkedAfterARestart(t *testing.T) {
	r, st := registryOnly(t)
	told(t, r, "telegram", Member{ChatID: "t1", Name: "Anna"})
	require.NoError(t, st.UnlinkChat(ctx, "telegram", "t1"))

	again := NewRegistry(st, nil) // the process started again: nothing is remembered in memory
	told(t, again, "telegram", Member{ChatID: "t1", Name: "Anna", Preview: "again"})
	_, found, err := st.Person(ctx, "telegram", "t1")
	require.NoError(t, err)
	require.False(t, found)
}

func TestTheOwnerCanLinkAnUnlinkedChatAgain(t *testing.T) {
	e, _, _ := twoDirectChats(t)
	require.NoError(t, e.LinkChat(ctx, "telegram", "t1", false))
	require.NoError(t, e.UnlinkChat(ctx, "telegram", "t1"))
	require.NoError(t, e.LinkChat(ctx, "telegram", "t1", false))
	person, err := e.PersonOf(ctx, store.ChatRef{Network: "telegram", ChatID: "t1"})
	require.NoError(t, err)
	require.NotZero(t, person)

	require.NoError(t, e.reg.NetworkChanged(ctx, "telegram", []Member{{ChatID: "t1", Name: "Anna"}}))
	require.NoError(t, e.UnlinkChat(ctx, "telegram", "t1"))
	e.reg = NewRegistry(e.st, e.localMembers)
	require.NoError(t, e.reg.NetworkChanged(ctx, "telegram", []Member{{ChatID: "t1", Name: "Anna"}}))
	person, err = e.PersonOf(ctx, store.ChatRef{Network: "telegram", ChatID: "t1"})
	require.NoError(t, err)
	require.Zero(t, person, "still unlinked after the restart")
	require.NoError(t, e.LinkChat(ctx, "telegram", "t1", false))
	person, err = e.PersonOf(ctx, store.ChatRef{Network: "telegram", ChatID: "t1"})
	require.NoError(t, err)
	require.NotZero(t, person)
}

func TestMessengersOwnChatsAreNotToldByANetwork(t *testing.T) {
	r, _ := registryOnly(t)
	told(t, r, store.NetworkMessenger, Member{ChatID: "m1", Name: "Fake"})
	rows, err := r.Rows(ctx)
	require.NoError(t, err)
	require.Empty(t, rows, "Messenger's chats come from its own store")
}

func TestRowsComeWokenFirstThenPinnedThenNewest(t *testing.T) {
	r, st := registryOnly(t)
	told(t, r, "telegram",
		Member{ChatID: "t1", Name: "A", LastActivityMS: 10},
		Member{ChatID: "t2", Name: "B", LastActivityMS: 20},
		Member{ChatID: "t3", Name: "C", LastActivityMS: 30},
		Member{ChatID: "t4", Name: "D", LastActivityMS: 5})
	names := func() (out []string) {
		rows, err := r.Rows(ctx)
		require.NoError(t, err)
		for _, row := range rows {
			out = append(out, row.Name)
		}
		return
	}
	require.Equal(t, []string{"C", "B", "A", "D"}, names())

	require.NoError(t, st.Pin(ctx, store.ChatRef{Network: "telegram", ChatID: "t1"}, true))
	require.Equal(t, []string{"A", "C", "B", "D"}, names(), "a pinned row first")

	// Two snoozes end: a woken row sits at the top, ordered by when it was due if that is later than its last message.
	require.NoError(t, st.Snooze(ctx, store.ChatRef{Network: "telegram", ChatID: "t4"}, 100))
	require.NoError(t, st.Snooze(ctx, store.ChatRef{Network: "telegram", ChatID: "t3"}, 25))
	_, err := st.WakeDue(ctx, 200)
	require.NoError(t, err)
	require.Equal(t, []string{"D", "C", "A", "B"}, names(), "D was due at 100, after C's last message at 30")
}

func TestRowsOrderByThePersonsPinAndAGroupsChatKey(t *testing.T) {
	r, st := registryOnly(t)
	told(t, r, "telegram",
		Member{ChatID: "t1", Name: "A", LastActivityMS: 10},
		Member{ChatID: "t2", Name: "B", LastActivityMS: 20},
		Member{ChatID: "-1", Name: "Team", IsGroup: true, LastActivityMS: 5})
	told(t, r, "whatsapp1", Member{ChatID: "w1", Name: "A on WA", LastActivityMS: 1})
	names := func() (out []string) {
		rows, err := r.Rows(ctx)
		require.NoError(t, err)
		for _, row := range rows {
			out = append(out, row.Name)
		}
		return
	}
	require.NoError(t, st.MergePersons(ctx, storedPerson(t, st, "telegram", "t1"), storedPerson(t, st, "whatsapp1", "w1")))
	require.Equal(t, []string{"B", "A", "Team"}, names())

	// Pinned through the chat that is not the row's newest: the person is pinned, not that chat.
	require.NoError(t, st.Pin(ctx, store.ChatRef{Network: "whatsapp1", ChatID: "w1"}, true))
	require.Equal(t, []string{"A", "B", "Team"}, names())
	require.NoError(t, st.Pin(ctx, store.ChatRef{Network: "whatsapp1", ChatID: "w1"}, false))

	// A group has no person: its chat key pins it.
	require.NoError(t, st.Pin(ctx, store.ChatRef{Network: "telegram", ChatID: "-1"}, true))
	require.Equal(t, []string{"Team", "B", "A"}, names())
	require.NoError(t, st.Snooze(ctx, store.ChatRef{Network: "telegram", ChatID: "t1"}, 50))
	_, err := st.WakeDue(ctx, 60)
	require.NoError(t, err)
	require.Equal(t, []string{"A", "Team", "B"}, names(), "the person's woken snooze comes first")
}

func storedPerson(t *testing.T, st *store.Store, network, chatID string) int64 {
	t.Helper()
	id, found, err := st.Person(ctx, network, chatID)
	require.NoError(t, err)
	require.True(t, found)
	return id
}
