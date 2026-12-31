package core

import (
	"fmt"
	"testing"
	"time"

	"github.com/stretchr/testify/require"

	"pigeon/engine/fakenet"
	"pigeon/engine/store"
)

func suggestions(t *testing.T, e *Engine, external ...Member) []Suggestion {
	t.Helper()
	tell(t, e, external)
	got, err := e.Registry().Suggestions(ctx)
	require.NoError(t, err)
	return got
}

func linkedExternal(t *testing.T, e *Engine, network, id string, m Member) Member {
	t.Helper()
	require.NoError(t, e.LinkChat(ctx, network, id, false))
	m.Network, m.ChatID = network, id
	return m
}

func TestSamePhoneNumberOnTwoNetworksIsSuggested(t *testing.T) {
	e, _, _ := loggedIn(t)
	wa := linkedExternal(t, e, "whatsapp1", "w1", Member{Name: "Ania K", Phone: "+48 600 100 200"})
	tg := linkedExternal(t, e, "telegram", "t1", Member{Name: "Anna", Phone: "48600100200"})
	got := suggestions(t, e, wa, tg)
	require.Len(t, got, 1)
	require.Equal(t, "phone", got[0].Reason)
	require.ElementsMatch(t, []string{"w1", "t1"}, []string{got[0].A.ChatID, got[0].B.ChatID})
}

func TestSameNameOnTwoNetworksIsSuggested(t *testing.T) {
	e, _, _ := loggedIn(t)
	wa := linkedExternal(t, e, "whatsapp1", "w1", Member{Name: "Zoë  Nowak"})
	tg := linkedExternal(t, e, "telegram", "t1", Member{Name: " zoe nowak"})
	got := suggestions(t, e, wa, tg)
	require.Len(t, got, 1)
	require.Equal(t, "name", got[0].Reason)
}

func TestPhoneBeatsNameForOnePair(t *testing.T) {
	e, _, _ := loggedIn(t)
	wa := linkedExternal(t, e, "whatsapp1", "w1", Member{Name: "Anna", Phone: "+1"})
	tg := linkedExternal(t, e, "telegram", "t1", Member{Name: "Anna", Phone: "+1"})
	got := suggestions(t, e, wa, tg)
	require.Len(t, got, 1)
	require.Equal(t, "phone", got[0].Reason)
}

func TestMessengerAndInstagramGetNameSuggestionsOnly(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.AddChat("anna", fakenet.ChatSpec{Direct: true})
	net.Deliver("anna", "m1", "them", "hi")
	wa := linkedExternal(t, e, "whatsapp1", "w1", Member{Name: "Different", Phone: "+48600100200"})
	ig := linkedExternal(t, e, "instagram", "i1", Member{Name: "Other", Phone: "+48600100200"})
	require.Empty(t, suggestions(t, e, wa, ig), "a number on Instagram means nothing")

	anna := onlyChat(t, e)
	wa2 := linkedExternal(t, e, "whatsapp2", "w2", Member{Name: anna.Name})
	got := suggestions(t, e, wa2, ig)
	require.Len(t, got, 1)
	require.Equal(t, "name", got[0].Reason)
}

func TestSameNameInTheSameNetworkIsNotSuggested(t *testing.T) {
	e, _, _ := loggedIn(t)
	a := linkedExternal(t, e, "telegram", "t1", Member{Name: "John"})
	b := linkedExternal(t, e, "telegram", "t2", Member{Name: "John"})
	require.Empty(t, suggestions(t, e, a, b))
}

func TestLinkedChatsAreNotSuggestedAgainAndGroupsAndRequestsAreSkipped(t *testing.T) {
	e, _, _ := loggedIn(t)
	wa := linkedExternal(t, e, "whatsapp1", "w1", Member{Name: "Anna"})
	tg := linkedExternal(t, e, "telegram", "t1", Member{Name: "Anna"})
	require.NoError(t, e.LinkChats(ctx, store.ChatRef{Network: "whatsapp1", ChatID: "w1"}, tgRef))
	require.Empty(t, suggestions(t, e, wa, tg))

	grp := Member{Network: "telegram", ChatID: "-1", Name: "Anna", IsGroup: true}
	req := linkedExternal(t, e, "whatsapp2", "w2", Member{Name: "Anna", Request: true})
	require.Empty(t, suggestions(t, e, wa, grp, req))
}

func TestDismissedSuggestionNeverComesBack(t *testing.T) {
	e, _, _ := loggedIn(t)
	wa := linkedExternal(t, e, "whatsapp1", "w1", Member{Name: "Anna"})
	tg := linkedExternal(t, e, "telegram", "t1", Member{Name: "Anna"})
	require.Len(t, suggestions(t, e, wa, tg), 1)
	require.NoError(t, e.DismissSuggestion(ctx, wa.ref(), tgRef))
	require.Empty(t, suggestions(t, e, wa, tg))

	// Reopened and with a phone number that now matches: still dismissed.
	wa.Phone, tg.Phone = "+1", "+1"
	require.Empty(t, suggestions(t, e, wa, tg))
}

func TestDismissingCoversEveryChatOfBothPeople(t *testing.T) {
	e, _, _ := loggedIn(t)
	wa := linkedExternal(t, e, "whatsapp1", "w1", Member{Name: "Anna"})
	ig := linkedExternal(t, e, "instagram", "i1", Member{Name: "Anna"})
	tg := linkedExternal(t, e, "telegram", "t1", Member{Name: "Anna"})
	require.NoError(t, e.LinkChats(ctx, store.ChatRef{Network: "whatsapp1", ChatID: "w1"}, store.ChatRef{Network: "instagram", ChatID: "i1"}))
	got := suggestions(t, e, wa, ig, tg)
	require.Len(t, got, 1, "one suggestion for the pair of people, not one per chat")
	require.NoError(t, e.DismissSuggestion(ctx, got[0].A.ref(), got[0].B.ref()))
	require.Empty(t, suggestions(t, e, wa, ig, tg))
}

func TestSuggestionNeverLinksByItself(t *testing.T) {
	e, _, _ := loggedIn(t)
	wa := linkedExternal(t, e, "whatsapp1", "w1", Member{Name: "Anna"})
	tg := linkedExternal(t, e, "telegram", "t1", Member{Name: "Anna"})
	suggestions(t, e, wa, tg)
	ida, err := e.PersonOf(ctx, wa.ref())
	require.NoError(t, err)
	idb, err := e.PersonOf(ctx, tgRef)
	require.NoError(t, err)
	require.NotEqual(t, ida, idb)
}

func TestPhoneMatchWinsOverNameMatchBetweenTheSamePeople(t *testing.T) {
	e, _, _ := loggedIn(t)
	wa := linkedExternal(t, e, "whatsapp1", "w1", Member{Name: "Anna", Phone: "+5"})
	ig := linkedExternal(t, e, "instagram", "i1", Member{Name: "Zed", LastActivityMS: 9})
	tg := linkedExternal(t, e, "telegram", "t1", Member{Name: "Zed", Phone: "+5"})
	require.NoError(t, e.LinkChats(ctx, wa.ref(), ig.ref()))
	for _, order := range [][]Member{{wa, ig, tg}, {tg, ig, wa}, {ig, tg, wa}} {
		got := suggestions(t, e, order...)
		require.Len(t, got, 1)
		require.Equal(t, "phone", got[0].Reason)
	}
}

func TestPhoneSuggestionsComeBeforeNameSuggestions(t *testing.T) {
	e, _, _ := loggedIn(t)
	n1 := linkedExternal(t, e, "whatsapp1", "n1", Member{Name: "Same", LastActivityMS: 100})
	n2 := linkedExternal(t, e, "telegram", "n2", Member{Name: "Same", LastActivityMS: 100})
	p1 := linkedExternal(t, e, "whatsapp1", "p1", Member{Name: "A", Phone: "+7", LastActivityMS: 1})
	p2 := linkedExternal(t, e, "telegram", "p2", Member{Name: "B", Phone: "+7", LastActivityMS: 1})
	got := suggestions(t, e, n1, n2, p1, p2)
	require.Len(t, got, 2)
	require.Equal(t, []string{"phone", "name"}, []string{got[0].Reason, got[1].Reason})
}

func TestSuggestingAmongThousandsOfChatsDoesNotCompareEveryPair(t *testing.T) {
	var members []Member
	links := map[store.ChatRef]int64{}
	for i := range 3000 {
		for n, network := range []string{"telegram", "whatsapp1"} {
			m := Member{Network: network, ChatID: fmt.Sprintf("%s-%d", network, i),
				Name: fmt.Sprintf("Zoë Número %d%s", i, network), Phone: fmt.Sprintf("+48 %d", 600000+n*100000+i)}
			members = append(members, m)
			links[m.ref()] = int64(len(members))
		}
	}
	start := time.Now()
	require.Empty(t, suggest(members, links, nil))
	require.Less(t, time.Since(start), time.Second)
}

func TestNamesThatDifferOnlyInPolishLettersOrPunctuationAreSuggested(t *testing.T) {
	e, _, _ := loggedIn(t)
	wa := linkedExternal(t, e, "whatsapp1", "w1", Member{Name: "Łukasz Żółw"})
	tg := linkedExternal(t, e, "telegram", "t1", Member{Name: "Lukasz Zolw."})
	got := suggestions(t, e, wa, tg)
	require.Len(t, got, 1)
	require.Equal(t, "name", got[0].Reason)
}

func TestSmsAndWhatsAppWithOneNumberAreSuggested(t *testing.T) {
	e, _, _ := loggedIn(t)
	wa := linkedExternal(t, e, "whatsapp1", "w1", Member{Name: "Anna", Phone: "+12025550100"})
	sms := linkedExternal(t, e, "sms", "7", Member{Name: "+12025550100", Phone: "+12025550100"})
	got := suggestions(t, e, wa, sms)
	require.Len(t, got, 1)
	require.Equal(t, "phone", got[0].Reason)
}

// A short code or a sender with a name has no number: it is nobody to link, even under a person's name.
func TestAnSmsSenderWithoutANumberIsNeverSuggested(t *testing.T) {
	e, _, _ := loggedIn(t)
	wa := linkedExternal(t, e, "whatsapp1", "w1", Member{Name: "MyBank"})
	sms := linkedExternal(t, e, "sms", "8", Member{Name: "MYBANK"})
	require.Empty(t, suggestions(t, e, wa, sms))
}
