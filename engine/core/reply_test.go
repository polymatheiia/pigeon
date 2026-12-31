package core

import (
	"testing"

	"github.com/stretchr/testify/require"

	"pigeon/engine/fakenet"
	"pigeon/engine/store"
)

var tgRef = store.ChatRef{Network: "telegram", ChatID: "t1"}

// annaOnTwoNetworks links Messenger's anna and a Telegram chat as one person,
// and returns the person and the Telegram chat as the app reports it.
func annaOnTwoNetworks(t *testing.T) (*Engine, *fakenet.Network, map[string]store.Chat, int64, Member) {
	t.Helper()
	e, net, c := twoDirectChats(t)
	tg := telegramChat(t, e, "t1", Member{Name: "Anna"})
	require.NoError(t, e.LinkChats(ctx, ref(c["anna"]), tgRef))
	return e, net, c, personOf(t, e, c["anna"]), tg
}

func targets(t *testing.T, e *Engine, person int64, external ...Member) ReplyTargets {
	t.Helper()
	tell(t, e, external)
	got, err := e.Registry().ReplyTargets(ctx, person)
	require.NoError(t, err)
	return got
}

func TestReplyGoesToTheNetworkTheyWroteOnLast(t *testing.T) {
	e, _, c, person, tg := annaOnTwoNetworks(t)
	messenger := ref(c["anna"])

	tg.LastIncomingMS = 1 << 50
	require.Equal(t, tgRef, targets(t, e, person, tg).Default)

	tg.LastIncomingMS = 1
	require.Equal(t, messenger, targets(t, e, person, tg).Default)
}

func TestReplyChoicesAreTheirChatsOnly(t *testing.T) {
	e, _, c, person, tg := annaOnTwoNetworks(t)
	got := targets(t, e, person, tg, Member{Network: "telegram", ChatID: "stranger", Name: "Eve"})
	var choices []store.ChatRef
	for _, m := range got.Choices {
		choices = append(choices, store.ChatRef{Network: m.Network, ChatID: m.ChatID})
	}
	require.ElementsMatch(t, []store.ChatRef{ref(c["anna"]), tgRef}, choices)
}

func TestReplyDefaultSkipsRequestsAndPrefersChatsThatAreNotArchived(t *testing.T) {
	e, _, c, person, tg := annaOnTwoNetworks(t)
	tg.LastIncomingMS = 1 << 50
	tg.Archived = true
	require.Equal(t, ref(c["anna"]), targets(t, e, person, tg).Default, "the archived chat is a choice, not the default")
	require.Len(t, targets(t, e, person, tg).Choices, 2)

	tg.Archived = false
	tg.Request = true
	got := targets(t, e, person, tg)
	require.Equal(t, ref(c["anna"]), got.Default)
	require.Len(t, got.Choices, 1, "a request takes no reply")
}

func TestReplyHasNoDefaultWhenEveryChatIsArchivedOrARequest(t *testing.T) {
	got := replyTargets([]Member{{Network: "telegram", ChatID: "1", Archived: true}, {Network: "telegram", ChatID: "2", Request: true}})
	require.Zero(t, got.Default)
	require.Len(t, got.Choices, 1)
}

func TestReplyWithNoIncomingMessageGoesToTheMostRecentChat(t *testing.T) {
	e, _, _, person, tg := annaOnTwoNetworks(t)
	tg.LastActivityMS = 1 << 50
	tg.LastIncomingMS = 0
	// Messenger has an incoming message, so it wins over a chat they never wrote in.
	require.Equal(t, store.NetworkMessenger, targets(t, e, person, tg).Default.Network)
}

func TestReplyRefusesAChatThatIsNotTheirs(t *testing.T) {
	e, net, c, person, _ := annaOnTwoNetworks(t)
	_, err := e.SendToPerson(ctx, person, ref(c["anna2"]), "wrong person")
	require.ErrorIs(t, err, ErrNotTheirChat)
	require.Empty(t, net.Sent())
	require.ErrorIs(t, e.CheckReplyTarget(ctx, person, store.ChatRef{Network: "telegram", ChatID: "elsewhere"}), ErrNotTheirChat)
	require.ErrorIs(t, e.CheckReplyTarget(ctx, 9999, tgRef), ErrNotTheirChat)
	require.NoError(t, e.CheckReplyTarget(ctx, person, tgRef))
}

func TestSendToPersonSendsOnTheChosenMessengerChat(t *testing.T) {
	e, net, c, person, _ := annaOnTwoNetworks(t)
	id, err := e.SendToPerson(ctx, person, ref(c["anna"]), "hello")
	require.NoError(t, err)
	require.NotEmpty(t, id)
	require.Equal(t, 1, len(net.Sent()))
	require.Equal(t, "hello", messages(t, e, c["anna"].ID)[len(messages(t, e, c["anna"].ID))-1].Body)
	require.Len(t, messages(t, e, c["anna2"].ID), 1)
}

func TestSendToPersonCannotSendOnANetworkTheEngineDoesNotRun(t *testing.T) {
	e, net, _, person, _ := annaOnTwoNetworks(t)
	_, err := e.SendToPerson(ctx, person, tgRef, "hello")
	require.ErrorIs(t, err, ErrNotHere)
	require.Empty(t, net.Sent())
}

func TestReplyDoesNotGoToSMSByItself(t *testing.T) {
	members := []Member{
		{Network: "sms", ChatID: "1", LastIncomingMS: 100, LastActivityMS: 100},
		{Network: "telegram", ChatID: "2", LastIncomingMS: 1},
	}
	got := replyTargets(members)
	require.Equal(t, store.ChatRef{Network: "telegram", ChatID: "2"}, got.Default)
	require.Len(t, got.Choices, 2, "SMS is still there to be chosen")

	members[1].Archived = true
	require.Equal(t, store.ChatRef{Network: "sms", ChatID: "1"}, replyTargets(members).Default)
}
