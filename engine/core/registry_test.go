package core

import (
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
