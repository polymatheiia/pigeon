package store

import (
	"math"
	"testing"

	"github.com/stretchr/testify/require"
)

// anna has a Messenger chat "m" and a Telegram chat "t"; bob has "b".
func thread(t *testing.T) (s *Store, anna int64) {
	t.Helper()
	s = open(t)
	messenger, telegram := linkedPairNamed(t, s, "m", "t")
	require.NoError(t, s.MergePersons(ctx, messenger, telegram))
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "b"}))
	return s, messenger
}

func linkedPairNamed(t *testing.T, s *Store, messengerChat, telegramChat string) (int64, int64) {
	t.Helper()
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: messengerChat}))
	messenger, _ := personOf(t, s, NetworkMessenger, messengerChat)
	telegram, err := s.LinkChat(ctx, "telegram", telegramChat, false)
	require.NoError(t, err)
	return messenger, telegram
}

func page(t *testing.T, s *Store, person int64, beforeMS int64, beforeID string, limit int, loadable ...string) ThreadPage {
	t.Helper()
	p, err := s.PersonMessages(ctx, person, beforeMS, beforeID, limit, loadable)
	require.NoError(t, err)
	return p
}

func ids(ms []Message) (out []string) {
	for _, m := range ms {
		out = append(out, m.ID)
	}
	return
}

func TestPersonMessagesMergeChatsByTimeThenID(t *testing.T) {
	s, anna := thread(t)
	insert(t, s, Message{ID: "m1", ChatID: "m", TimestampMS: 100})
	insert(t, s, Message{ID: "t1", ChatID: "t", TimestampMS: 150})
	insert(t, s, Message{ID: "t2", ChatID: "t", TimestampMS: 200})
	insert(t, s, Message{ID: "m2", ChatID: "m", TimestampMS: 200})
	insert(t, s, Message{ID: "other", ChatID: "b", TimestampMS: 120})
	got := page(t, s, anna, math.MaxInt64, "", 10)
	require.Equal(t, []string{"m1", "t1", "m2", "t2"}, ids(got.Messages), "oldest first, ties by ID, nobody else's")
	require.Equal(t, "t", got.Messages[1].ChatID, "each message keeps its chat")
}

func TestPersonMessagesPageThroughSameMillisecondAcrossChats(t *testing.T) {
	s, anna := thread(t)
	insert(t, s, Message{ID: "a", ChatID: "m", TimestampMS: 100})
	for i, id := range []string{"b", "c", "d", "e", "f"} {
		chat := []string{"m", "t"}[i%2]
		insert(t, s, Message{ID: id, ChatID: chat, TimestampMS: 200})
	}
	var seen []string
	beforeMS, beforeID := int64(math.MaxInt64), ""
	for {
		p := page(t, s, anna, beforeMS, beforeID, 2)
		if len(p.Messages) == 0 {
			break
		}
		for i := len(p.Messages) - 1; i >= 0; i-- {
			seen = append(seen, p.Messages[i].ID)
		}
		beforeMS, beforeID = p.Messages[0].TimestampMS, p.Messages[0].ID
	}
	require.Equal(t, []string{"f", "e", "d", "c", "b", "a"}, seen, "no message is skipped at a page boundary")
}

func TestPersonMessagesAfterSplitAreEachChatsOwn(t *testing.T) {
	s, anna := thread(t)
	insert(t, s, Message{ID: "m1", ChatID: "m", TimestampMS: 1})
	insert(t, s, Message{ID: "t1", ChatID: "t", TimestampMS: 2})
	split, err := s.SplitChat(ctx, "telegram", "t")
	require.NoError(t, err)
	require.Equal(t, []string{"m1"}, ids(page(t, s, anna, math.MaxInt64, "", 10).Messages))
	require.Equal(t, []string{"t1"}, ids(page(t, s, split, math.MaxInt64, "", 10).Messages))
}

func TestPersonMessagesStopAtTheChatStillLoading(t *testing.T) {
	s, anna := thread(t)
	// Telegram has only loaded back to 50; Messenger goes back to 10.
	for _, m := range []Message{
		{ID: "t50", ChatID: "t", TimestampMS: 50}, {ID: "t60", ChatID: "t", TimestampMS: 60},
		{ID: "m10", ChatID: "m", TimestampMS: 10}, {ID: "m20", ChatID: "m", TimestampMS: 20},
		{ID: "m55", ChatID: "m", TimestampMS: 55}, {ID: "m70", ChatID: "m", TimestampMS: 70},
	} {
		insert(t, s, m)
	}
	got := page(t, s, anna, math.MaxInt64, "", 10, "t")
	require.Equal(t, []string{"t50", "m55", "t60", "m70"}, ids(got.Messages), "nothing older than Telegram's oldest yet")
	require.Equal(t, []string{"t"}, got.Behind, "Telegram has to load before the thread goes on")

	// Telegram loads 30 and 40 meanwhile. The next page starts where the last stopped.
	insert(t, s, Message{ID: "t30", ChatID: "t", TimestampMS: 30})
	insert(t, s, Message{ID: "t40", ChatID: "t", TimestampMS: 40})
	got = page(t, s, anna, 50, "t50", 10, "t")
	require.Equal(t, []string{"t30", "t40"}, ids(got.Messages), "the late history is not skipped, Messenger's 10 and 20 wait")
	require.Equal(t, []string{"t"}, got.Behind)

	// Once Telegram has nothing older, the rest shows.
	got = page(t, s, anna, 30, "t30", 10)
	require.Equal(t, []string{"m10", "m20"}, ids(got.Messages))
	require.Empty(t, got.Behind)
}

func TestPersonMessagesNoOneBehindWhenPageIsNotNearIt(t *testing.T) {
	s, anna := thread(t)
	insert(t, s, Message{ID: "t10", ChatID: "t", TimestampMS: 10})
	for i, ms := range []int64{20, 30, 40} {
		insert(t, s, Message{ID: string(rune('a' + i)), ChatID: "m", TimestampMS: ms})
	}
	got := page(t, s, anna, math.MaxInt64, "", 2, "t")
	require.Equal(t, []string{"b", "c"}, ids(got.Messages))
	require.Empty(t, got.Behind, "Telegram's oldest is further back than this page")
}

func TestPersonMessagesBehindWhenNothingOlderIsShown(t *testing.T) {
	s, anna := thread(t)
	insert(t, s, Message{ID: "t50", ChatID: "t", TimestampMS: 50})
	insert(t, s, Message{ID: "m10", ChatID: "m", TimestampMS: 10})
	got := page(t, s, anna, 50, "t50", 10, "t")
	require.Empty(t, got.Messages)
	require.Equal(t, []string{"t"}, got.Behind)
}

func TestPersonMessagesOfAPersonThatIsGone(t *testing.T) {
	s := open(t)
	got := page(t, s, 404, math.MaxInt64, "", 10)
	require.Empty(t, got.Messages)
	require.Empty(t, got.Behind)
}

func TestPersonMessagesStopAtTheNewestOfSeveralLoadingChats(t *testing.T) {
	s, anna := thread(t)
	insert(t, s, Message{ID: "m10", ChatID: "m", TimestampMS: 10})
	insert(t, s, Message{ID: "t50", ChatID: "t", TimestampMS: 50})
	insert(t, s, Message{ID: "m60", ChatID: "m", TimestampMS: 60})
	got := page(t, s, anna, math.MaxInt64, "", 10, "m", "t")
	require.Equal(t, []string{"t50", "m60"}, ids(got.Messages))
	require.Equal(t, []string{"t"}, got.Behind, "Messenger's older message is not yet in range")
}
