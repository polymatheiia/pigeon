package core

import (
	"testing"

	"github.com/stretchr/testify/require"

	"unifiedmessenger/engine/fakenet"
	"unifiedmessenger/engine/store"
)

// telegramChat is a chat of the app's own Telegram source, linked to a person
// here as the app does it.
func telegramChat(t *testing.T, e *Engine, id string, m Member) Member {
	t.Helper()
	require.NoError(t, e.LinkChat(ctx, "telegram", id, false))
	m.Network, m.ChatID = "telegram", id
	return m
}

func rowFor(t *testing.T, rows []PersonRow, person int64) PersonRow {
	t.Helper()
	for _, r := range rows {
		if r.PersonID == person {
			return r
		}
	}
	t.Fatalf("no row for person %d in %+v", person, rows)
	return PersonRow{}
}

func people(t *testing.T, e *Engine, external ...Member) []PersonRow {
	t.Helper()
	tell(t, e, external)
	rows, err := e.Registry().Rows(ctx)
	require.NoError(t, err)
	return rows
}

// tell makes the registry know exactly these chats of the networks the app keeps: each network that
// has some is told of them, and one told of earlier that has none now is told it has none.
func tell(t *testing.T, e *Engine, chats []Member) {
	t.Helper()
	byNetwork := map[string][]Member{}
	for _, m := range chats {
		if !store.Local(m.Network) {
			byNetwork[m.Network] = append(byNetwork[m.Network], m)
		}
	}
	e.reg.mu.Lock()
	for network := range e.reg.told {
		if _, ok := byNetwork[network]; !ok {
			byNetwork[network] = nil
		}
	}
	e.reg.mu.Unlock()
	for network, members := range byNetwork {
		require.NoError(t, e.Registry().NetworkChanged(ctx, network, members))
	}
}

func TestLinkedChatsAreOneRowAcrossNetworks(t *testing.T) {
	e, _, c := twoDirectChats(t)
	tg := telegramChat(t, e, "t1", Member{Name: "Anna", Preview: "tg hello", LastActivityMS: 1 << 50})
	require.NoError(t, e.LinkChats(ctx, ref(c["anna"]), store.ChatRef{Network: "telegram", ChatID: "t1"}))

	rows := people(t, e, tg)
	require.Len(t, rows, 2, "anna with telegram, and anna2")
	row := rowFor(t, rows, personOf(t, e, c["anna"]))
	require.Len(t, row.Members, 2)
	require.Equal(t, "tg hello", row.Preview, "the newest chat gives the preview")
	require.Equal(t, int64(1<<50), row.LastActivityMS)
	require.Equal(t, "telegram", rows[0].Members[0].Network, "newest row first")
}

func TestPersonIsUnreadIfAnyLinkedChatIs(t *testing.T) {
	e, _, c := twoDirectChats(t)
	require.NoError(t, e.MarkRead(ctx, c["anna"].ID))
	tg := telegramChat(t, e, "t1", Member{Name: "Anna", Unread: true})
	require.NoError(t, e.LinkChats(ctx, ref(c["anna"]), store.ChatRef{Network: "telegram", ChatID: "t1"}))

	row := rowFor(t, people(t, e, tg), personOf(t, e, c["anna"]))
	require.True(t, row.Unread)
	tg.Unread = false
	row = rowFor(t, people(t, e, tg), personOf(t, e, c["anna"]))
	require.False(t, row.Unread)
}

func TestMuteIsPerNetwork(t *testing.T) {
	e, _, c := twoDirectChats(t)
	tg := telegramChat(t, e, "t1", Member{Name: "Anna", Muted: true})
	require.NoError(t, e.LinkChats(ctx, ref(c["anna"]), store.ChatRef{Network: "telegram", ChatID: "t1"}))
	row := rowFor(t, people(t, e, tg), personOf(t, e, c["anna"]))
	require.False(t, row.Muted, "Messenger still notifies")
	require.True(t, row.Notifies("messenger", c["anna"].ID))
	require.False(t, row.Notifies("telegram", "t1"))
	require.False(t, row.Notifies("telegram", "unknown"))
}

func TestRowIsMutedOnlyWhenEveryNetworkIs(t *testing.T) {
	rows := buildRows([]Member{
		{Network: "telegram", ChatID: "1", Muted: true},
		{Network: "whatsapp1", ChatID: "2", Muted: true},
	}, map[store.ChatRef]int64{{Network: "telegram", ChatID: "1"}: 5, {Network: "whatsapp1", ChatID: "2"}: 5}, nil)
	require.Len(t, rows, 1)
	require.True(t, rows[0].Muted)
}

func TestArchivedTelegramChatLeavesTheRowButStaysInTheThread(t *testing.T) {
	e, _, c := twoDirectChats(t)
	require.NoError(t, e.MarkRead(ctx, c["anna"].ID))
	tg := telegramChat(t, e, "t1", Member{Name: "Anna", Preview: "old", LastActivityMS: 1 << 50, Unread: true, Archived: true})
	require.NoError(t, e.LinkChats(ctx, ref(c["anna"]), store.ChatRef{Network: "telegram", ChatID: "t1"}))
	row := rowFor(t, people(t, e, tg), personOf(t, e, c["anna"]))
	require.NotEqual(t, "old", row.Preview)
	require.NotEqual(t, int64(1<<50), row.LastActivityMS)
	require.False(t, row.Unread, "an archived chat does not make the row unread")
	require.Len(t, row.Members, 2, "the thread still has it")
	require.True(t, row.Members[0].Archived || row.Members[1].Archived)
}

func TestPersonWithOnlyArchivedChatsHasNoRow(t *testing.T) {
	e, _, _ := twoDirectChats(t)
	tg := telegramChat(t, e, "t1", Member{Name: "Zed", Archived: true})
	for _, r := range people(t, e, tg) {
		require.NotEqual(t, "telegram", r.Members[0].Network)
	}
}

func TestPersonWhoseChatsAreAllRequestsStaysUnderRequests(t *testing.T) {
	e, net, c := twoDirectChats(t)
	net.AddChat("r1", fakenet.ChatSpec{Direct: true, Request: true})
	net.Deliver("r1", "mr", "eve", "hi")
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	var request store.Chat
	for _, ch := range chats {
		if ch.Request {
			request = ch
		}
	}
	tg := telegramChat(t, e, "t1", Member{Name: "Eve", Request: true})
	// Two requests on two networks: one person only by a hand that accepted nothing.
	require.NoError(t, e.st.MergePersons(ctx, personOf(t, e, request), mustPerson(t, e, "telegram", "t1")))
	row := rowFor(t, people(t, e, tg), personOf(t, e, request))
	require.True(t, row.Request)
	require.False(t, rowFor(t, people(t, e, tg), personOf(t, e, c["anna"])).Request)

	tg.Request = false
	require.False(t, rowFor(t, people(t, e, tg), personOf(t, e, request)).Request, "one accepted chat brings the person into the inbox")
}

func mustPerson(t *testing.T, e *Engine, network, chatID string) int64 {
	t.Helper()
	id, found, err := e.st.Person(ctx, network, chatID)
	require.NoError(t, err)
	require.True(t, found)
	return id
}

func TestGroupsAndNewChatsGetARowEach(t *testing.T) {
	e, _, _ := twoDirectChats(t)
	rows := people(t, e,
		Member{Network: "telegram", ChatID: "-100", Name: "Team", IsGroup: true},
		Member{Network: "whatsapp1", ChatID: "w9", Name: "New"})
	require.Len(t, rows, 4)
	for _, r := range rows {
		switch r.Members[0].ChatID {
		case "-100":
			require.Zero(t, r.PersonID, "a group has no person")
			require.Len(t, r.Members, 1)
		case "w9":
			require.NotZero(t, r.PersonID, "a chat the registry learns of is linked")
			require.Len(t, r.Members, 1)
		}
	}
}

func TestExternalMemberOfMessengerIsIgnored(t *testing.T) {
	e, _, c := twoDirectChats(t)
	rows := people(t, e, Member{Network: "messenger", ChatID: c["anna"].ID, Name: "fake"})
	require.Len(t, rows, 2)
	for _, r := range rows {
		require.Len(t, r.Members, 1)
		require.NotEqual(t, "fake", r.Members[0].Name)
	}
}

func TestOwnerChoosesTheNameAndPictureOfAPerson(t *testing.T) {
	e, _, c := twoDirectChats(t)
	tg := telegramChat(t, e, "t1", Member{Name: "Ania", LastActivityMS: 1 << 50})
	require.NoError(t, e.LinkChats(ctx, ref(c["anna"]), store.ChatRef{Network: "telegram", ChatID: "t1"}))
	person := personOf(t, e, c["anna"])

	row := rowFor(t, people(t, e, tg), person)
	require.Equal(t, "Ania", row.Name, "the newest chat's name until the owner chooses")
	require.Equal(t, store.ChatRef{Network: "telegram", ChatID: "t1"}, row.Picture)

	require.NoError(t, e.SetPersonName(ctx, person, "  Anna K  "))
	require.NoError(t, e.SetPersonPicture(ctx, person, ref(c["anna"])))
	row = rowFor(t, people(t, e, tg), person)
	require.Equal(t, "Anna K", row.Name)
	require.Equal(t, ref(c["anna"]), row.Picture)

	require.ErrorIs(t, e.SetPersonPicture(ctx, person, ref(c["anna2"])), ErrNotTheirChat)

	// Taking the chosen picture's chat out of the person falls back.
	require.NoError(t, e.SplitChat(ctx, ref(c["anna"])))
	row = rowFor(t, people(t, e, tg), person)
	require.Equal(t, "Anna K", row.Name)
	require.Equal(t, store.ChatRef{Network: "telegram", ChatID: "t1"}, row.Picture)

	require.NoError(t, e.SetPersonName(ctx, person, ""))
	require.Equal(t, "Ania", rowFor(t, people(t, e, tg), person).Name)
}
