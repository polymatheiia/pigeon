package store

import (
	"errors"
	"testing"

	"github.com/stretchr/testify/require"
)

var errBoom = errors.New("boom")

func exported(t *testing.T, s *Store) (out []MessageRow) {
	t.Helper()
	require.NoError(t, s.ExportMessages(ctx, func(m MessageRow) error {
		out = append(out, m)
		return nil
	}))
	return out
}

func TestExportMessagesLeavesOutWhatIsNotBackedUp(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "A"}))
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "req", Name: "Stranger"}))
	require.NoError(t, s.SetRequest(ctx, "req", true))
	insert(t, s, Message{ID: "ok", ChatID: "c1", Body: "kept", Status: "sent", TimestampMS: 1})
	insert(t, s, Message{ID: "received", ChatID: "c1", Body: "kept too", TimestampMS: 2})
	for i, status := range []string{"pending", "failed", "unknown"} {
		insert(t, s, Message{ID: status, ChatID: "c1", Body: "x", Status: status, TimestampMS: int64(10 + i)})
	}
	insert(t, s, Message{ID: "asked", ChatID: "req", Body: "x", TimestampMS: 3})

	var ids []string
	for _, m := range exported(t, s) {
		ids = append(ids, m.ID)
	}
	require.Equal(t, []string{"ok", "received"}, ids)
}

func TestExportMessagesInOrderWithMediaReactionsAndMarks(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "b", ChatID: "c2", Body: "later chat", TimestampMS: 1})
	insert(t, s, Message{ID: "z", ChatID: "c1", Body: "same time, higher id", TimestampMS: 5})
	insert(t, s, Message{ID: "a", ChatID: "c1", Body: "same time", TimestampMS: 5})
	insert(t, s, Message{ID: "p", ChatID: "c1", TimestampMS: 3, Media: &Media{Kind: "photo", Name: "P.jpg", MIME: "image/jpeg",
		Size: 9, Path: "/m/p", MediaInfo: MediaInfo{Width: 4, Height: 3, DurationMS: 7}}})
	require.NoError(t, s.SetReplyTo(ctx, "a", "p"))
	require.NoError(t, s.EditMessageMarked(ctx, "z", "edited"))
	_, err := s.SetReaction(ctx, Reaction{EventID: "r2", MessageID: "p", SenderID: "me", SenderName: "Me", Emoji: "x", FromMe: true, TimestampMS: 9})
	require.NoError(t, err)
	_, err = s.SetReaction(ctx, Reaction{EventID: "r1", MessageID: "p", SenderID: "u", SenderName: "U", Emoji: "y", TimestampMS: 9})
	require.NoError(t, err)

	got := exported(t, s)
	var ids []string
	for _, m := range got {
		ids = append(ids, m.ChatID+"/"+m.ID)
	}
	require.Equal(t, []string{"c1/p", "c1/a", "c1/z", "c2/b"}, ids)
	require.Equal(t, &MediaRow{Kind: "photo", Name: "P.jpg", MIME: "image/jpeg", Size: 9, Width: 4, Height: 3, DurationMS: 7, Path: "/m/p"}, got[0].Media)
	require.Equal(t, []ReactionRow{
		{EventID: "r1", SenderID: "u", SenderName: "U", Emoji: "y", TimestampMS: 9},
		{EventID: "r2", SenderID: "me", SenderName: "Me", Emoji: "x", FromMe: true, TimestampMS: 9},
	}, got[0].Reactions)
	require.Equal(t, "p", got[1].ReplyTo)
	require.True(t, got[2].Edited)
	require.Equal(t, "edited", got[2].Body)
	require.Nil(t, got[3].Media)
}

func TestExportMessagesUnsentCarriesNothing(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "u", ChatID: "c1", Body: "SECRET", TimestampMS: 1})
	_, err := s.SetReaction(ctx, Reaction{EventID: "r", MessageID: "u", SenderID: "x", Emoji: "y", TimestampMS: 2})
	require.NoError(t, err)
	_, _, err = s.MarkUnsent(ctx, "u")
	require.NoError(t, err)
	got := exported(t, s)
	require.Len(t, got, 1)
	require.True(t, got[0].Unsent)
	require.Empty(t, got[0].Body)
	require.Empty(t, got[0].Reactions)
	require.Nil(t, got[0].Media)
}

func TestExportMessagesStopsOnTheCallbacksError(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "a", ChatID: "c1", Body: "x", TimestampMS: 1})
	insert(t, s, Message{ID: "b", ChatID: "c1", Body: "x", TimestampMS: 2})
	calls := 0
	err := s.ExportMessages(ctx, func(MessageRow) error { calls++; return errBoom })
	require.ErrorIs(t, err, errBoom)
	require.Equal(t, 1, calls)
}

func TestExportAppHasChatsLinksAndOrganising(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "Anna", Network: "messenger", AccountID: "me"}))
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "g1", Name: "Group", IsGroup: true, Network: "messenger", AccountID: "me"}))
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "req", Name: "R"}))
	require.NoError(t, s.SetRequest(ctx, "req", true))
	anna, found, err := s.Person(ctx, NetworkMessenger, "c1")
	require.NoError(t, err)
	require.True(t, found)
	_, err = s.LinkChat(ctx, "telegram", "tg9", false)
	require.NoError(t, err)
	tg, _, _ := s.Person(ctx, "telegram", "tg9")
	require.NoError(t, s.MergePersons(ctx, anna, tg))
	require.NoError(t, s.SetPersonName(ctx, anna, "Ania"))
	require.NoError(t, s.SetPersonPicture(ctx, anna, ChatRef{Network: "telegram", ChatID: "tg9"}))
	require.NoError(t, s.Pin(ctx, ChatRef{Network: NetworkMessenger, ChatID: "c1"}, true))
	require.NoError(t, s.Snooze(ctx, ChatRef{Network: NetworkMessenger, ChatID: "c1"}, 77))
	require.NoError(t, s.AddScheduled(ctx, Scheduled{ID: "s1", Network: NetworkMessenger, ChatID: "c1", Body: "b", SendAtMS: 5, CreatedMS: 4}))

	app, err := s.ExportApp(ctx)
	require.NoError(t, err)
	require.Equal(t, []ChatRow{
		{ID: "c1", Name: "Anna", Network: "messenger", AccountID: "me"},
		{ID: "g1", Name: "Group", Network: "messenger", AccountID: "me", IsGroup: true},
	}, app.Chats)
	require.Equal(t, []LinkRow{
		{Network: NetworkMessenger, ChatID: "c1", Person: anna, Name: "Ania", PicNetwork: "telegram", PicChat: "tg9"},
		{Network: "telegram", ChatID: "tg9", Person: anna, Name: "Ania", PicNetwork: "telegram", PicChat: "tg9"},
	}, app.Links)
	require.Equal(t, []ChatRef{{Network: NetworkMessenger, ChatID: "c1"}, {Network: "telegram", ChatID: "tg9"}}, app.Pins)
	require.Len(t, app.Snoozes, 2)
	require.Equal(t, SnoozeRow{Network: NetworkMessenger, ChatID: "c1", UntilMS: 77}, app.Snoozes[0])
	require.Len(t, app.Scheduled, 1)
}

func TestExportAppOfAnEmptyStore(t *testing.T) {
	app, err := open(t).ExportApp(ctx)
	require.NoError(t, err)
	require.Empty(t, app.Chats)
	require.Empty(t, app.Links)
	require.Empty(t, app.Pins)
	require.Empty(t, app.Snoozes)
	require.Empty(t, app.Scheduled)
}

// coveredTables says, for every table of the store, how a backup treats it. A table that is in neither
// list fails the test: whoever adds one decides whether the owner loses it with the phone.
var coveredTables = map[string]string{
	"um_chat": "chats", "um_message": "messages, quotes, marks", "um_media": "files", "um_person": "chosen name and picture",
	"um_person_chat": "links", "um_reaction": "reactions", "um_pin": "pins", "um_snooze": "snoozes and reminders",
	"um_pin_person": "pins, written as the chats of the person", "um_snooze_person": "snoozes, written as the chats of the person",
	"um_scheduled": "scheduled messages", "um_folder": "folders", "um_folder_person": "folders, written as the chats of the person", "um_folder_chat": "folders, written as the chat",
}

var leftOutTables = map[string]string{
	"um_version":      "schema bookkeeping",
	"um_dismissed":    "suggestions turned down: cheap to turn down again",
	"um_picture":      "a cache of pictures the network gives again",
	"um_unlinked":     "the owner's unlinking, kept on this phone (owner decision 5: not in the backup)",
	"um_receipt_owed": "a read receipt not yet sent, kept on this phone: the network is told of it from here",
	"um_seen":         "up to when a chat without messages was read, kept on this phone: the network tells it again",
	"um_timed":        "messages, as their timed mark and time",
	"um_call":         "the mark of a call in a thread: the message's line of text is in the backup, the mark is not",
	"um_backup_tomb":  "the backup's own notes",
	"um_backup_state": "the backup's own notes",
	"sqlite_sequence": "bookkeeping",
	// The search index (FTS5) and its five shadow tables are made again from the messages.
	"um_message_fts": "search index, made again from the messages", "um_message_fts_data": "search index", "um_message_fts_idx": "search index",
	"um_message_fts_content": "search index", "um_message_fts_docsize": "search index", "um_message_fts_config": "search index",
}

func TestEveryTableIsCoveredOrLeftOutOnPurpose(t *testing.T) {
	st := open(t)
	rows, err := st.DB().Query(ctx, "SELECT name FROM sqlite_master WHERE type = 'table' AND name LIKE 'um_%' OR name = 'sqlite_sequence'")
	require.NoError(t, err)
	defer rows.Close()
	for rows.Next() {
		var name string
		require.NoError(t, rows.Scan(&name))
		_, covered := coveredTables[name]
		_, left := leftOutTables[name]
		if !covered && !left {
			t.Errorf("table %s is neither backed up nor left out on purpose", name)
		}
	}
}

func TestExportMonthsListsChatMonthsAndRangeGivesOnlyThatMonthWithItsReactions(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "A"}))
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c2", Name: "B"}))
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "req", Name: "Stranger"}))
	require.NoError(t, s.SetRequest(ctx, "req", true))
	const dec, jan = int64(1_765_000_000_000), int64(1_768_000_000_000) // 2025-12-06, 2026-01-09
	insert(t, s, Message{ID: "a", ChatID: "c1", Body: "x", TimestampMS: dec})
	insert(t, s, Message{ID: "b", ChatID: "c1", Body: "y", TimestampMS: dec + 5})
	insert(t, s, Message{ID: "c", ChatID: "c1", Body: "z", TimestampMS: jan})
	insert(t, s, Message{ID: "d", ChatID: "c2", Body: "w", TimestampMS: dec})
	insert(t, s, Message{ID: "r", ChatID: "req", Body: "w", TimestampMS: dec})
	insert(t, s, Message{ID: "p", ChatID: "c2", Body: "w", Status: "pending", TimestampMS: jan})
	_, err := s.DB().Exec(ctx, `INSERT INTO um_reaction (message_id, chat_id, event_id, sender_id, sender_name, emoji, from_me, timestamp_ms)
		VALUES ('b', 'c1', 'e1', 'u', 'U', 'x', false, 1), ('c', 'c1', 'e2', 'u', 'U', 'y', false, 2)`)
	require.NoError(t, err)

	months, err := s.ExportMonths(ctx)
	require.NoError(t, err)
	require.Equal(t, []ChatMonth{{"c1", "2025-12"}, {"c1", "2026-01"}, {"c2", "2025-12"}}, months)

	var got []MessageRow
	require.NoError(t, s.ExportMonth(ctx, ChatMonth{"c1", "2025-12"}, func(m MessageRow) error {
		got = append(got, m)
		return nil
	}))
	require.Len(t, got, 2)
	require.Equal(t, "a", got[0].ID)
	require.Equal(t, "b", got[1].ID)
	require.Len(t, got[1].Reactions, 1)
	require.Equal(t, "e1", got[1].Reactions[0].EventID)
}
