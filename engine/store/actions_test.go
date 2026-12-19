package store

import (
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"
)

func react(t *testing.T, s *Store, eventID, messageID, sender, emoji string, fromMe bool) {
	t.Helper()
	_, err := s.SetReaction(ctx, Reaction{EventID: eventID, MessageID: messageID, SenderID: sender,
		SenderName: sender, Emoji: emoji, FromMe: fromMe, TimestampMS: 1})
	require.NoError(t, err)
}

func annotated(t *testing.T, s *Store, chatID string) []Message {
	t.Helper()
	got, err := s.Annotate(ctx, messages(t, s, chatID))
	require.NoError(t, err)
	return got
}

func TestReactionsAreCountedPerEmoji(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "hi", TimestampMS: 100})
	react(t, s, "r1", "m1", "anna", "❤️", false)
	react(t, s, "r0", "m1", "me", "❤️", true)
	react(t, s, "r3", "m1", "bob", "👍", false)
	react(t, s, "r4", "m1", "carl", "❤️", false)
	got := annotated(t, s, "c1")[0]
	require.Equal(t, []MessageReaction{
		{Emoji: "❤️", Count: 3, Mine: true, Names: []string{"me", "anna", "carl"}},
		{Emoji: "👍", Count: 1, Names: []string{"bob"}},
	}, got.Reactions)
}

func TestReactionRedeliveryMakesOne(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", TimestampMS: 100})
	react(t, s, "r1", "m1", "anna", "❤️", false)
	added, err := s.SetReaction(ctx, Reaction{EventID: "r1", MessageID: "m1", SenderID: "anna", Emoji: "❤️"})
	require.NoError(t, err)
	require.False(t, added, "a reaction that is already stored is not new")
	require.Equal(t, 1, count(t, s, "um_reaction"))
}

func TestReactionToAnUnknownMessageIsNotKept(t *testing.T) {
	s := open(t)
	added, err := s.SetReaction(ctx, Reaction{EventID: "r1", MessageID: "gone", Emoji: "❤️"})
	require.NoError(t, err)
	require.False(t, added)
	require.Zero(t, count(t, s, "um_reaction"))
}

func TestRemovedReactionLeavesTheCount(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", TimestampMS: 100})
	react(t, s, "r1", "m1", "anna", "❤️", false)
	got, found, err := s.RemoveReaction(ctx, "r1")
	require.NoError(t, err)
	require.True(t, found)
	require.Equal(t, "m1", got.MessageID)
	require.Equal(t, "❤️", got.Emoji)
	require.Empty(t, annotated(t, s, "c1")[0].Reactions)
	_, found, err = s.RemoveReaction(ctx, "r1")
	require.NoError(t, err)
	require.False(t, found)
}

func TestOwnReactionIsFoundByMessageAndEmoji(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", TimestampMS: 100})
	react(t, s, "r1", "m1", "anna", "❤️", false)
	react(t, s, "r2", "m1", "me", "❤️", true)
	id, found, err := s.OwnReaction(ctx, "m1", "❤️")
	require.NoError(t, err)
	require.True(t, found)
	require.Equal(t, "r2", id)
	_, found, err = s.OwnReaction(ctx, "m1", "👍")
	require.NoError(t, err)
	require.False(t, found)
}

func TestQuoteResolvesTheCurrentTextOfTheOriginal(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", SenderName: "Anna", Body: "see you at six?", TimestampMS: 100})
	insert(t, s, Message{ID: "m2", ChatID: "c1", Body: "yes", TimestampMS: 200})
	require.NoError(t, s.SetReplyTo(ctx, "m2", "m1"))
	require.Equal(t, &Quote{MessageID: "m1", SenderName: "Anna", Body: "see you at six?"}, annotated(t, s, "c1")[1].ReplyTo)

	require.NoError(t, s.EditMessage(ctx, "m1", "see you at seven?"))
	require.Equal(t, "see you at seven?", annotated(t, s, "c1")[1].ReplyTo.Body, "the quote copies nothing")
}

func TestQuoteOfAMessageNotStoredSaysSo(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m2", ChatID: "c1", Body: "yes", TimestampMS: 200})
	require.NoError(t, s.SetReplyTo(ctx, "m2", "older"))
	require.Equal(t, &Quote{MessageID: "older", Missing: true}, annotated(t, s, "c1")[0].ReplyTo)
}

func TestEditMarksTheMessageEdited(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "teh", TimestampMS: 100})
	require.False(t, annotated(t, s, "c1")[0].Edited)
	require.NoError(t, s.EditMessage(ctx, "m1", "the"))
	require.False(t, annotated(t, s, "c1")[0].Edited, "an edit made without the mark does not show one")
	require.NoError(t, s.EditMessageMarked(ctx, "m1", "the"))
	require.True(t, annotated(t, s, "c1")[0].Edited)
}

func TestRedeliveryKeepsTheFacts(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "a", TimestampMS: 100})
	insert(t, s, Message{ID: "m2", ChatID: "c1", Body: "b", TimestampMS: 200})
	require.NoError(t, s.SetReplyTo(ctx, "m2", "m1"))
	require.NoError(t, s.EditMessageMarked(ctx, "m2", "b"))
	insert(t, s, Message{ID: "m2", ChatID: "c1", Body: "b2", TimestampMS: 200})
	got := annotated(t, s, "c1")[1]
	require.True(t, got.Edited)
	require.NotNil(t, got.ReplyTo)
}

func TestUnsendErasesTextFilesAndReactionsButKeepsTheLine(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "SECRET-TEXT", TimestampMS: 100,
		Media: &Media{Kind: "photo", Name: "SECRET-NAME.jpg", MIME: "image/jpeg", Size: 5, Path: "/cache/m1"}})
	insert(t, s, Message{ID: "m2", ChatID: "c1", Body: "reply", TimestampMS: 200})
	require.NoError(t, s.SetReplyTo(ctx, "m2", "m1"))
	react(t, s, "r1", "m1", "anna", "❤️", false)

	paths, found, err := s.MarkUnsent(ctx, "m1")
	require.NoError(t, err)
	require.True(t, found)
	require.Equal(t, []string{"/cache/m1"}, paths)

	got := annotated(t, s, "c1")
	require.True(t, got[0].Unsent)
	require.Empty(t, got[0].Body)
	require.Nil(t, got[0].Media)
	require.Empty(t, got[0].Reactions)
	require.Equal(t, &Quote{MessageID: "m1", Unsent: true}, got[1].ReplyTo)
	require.Zero(t, count(t, s, "um_reaction"))
	require.Zero(t, count(t, s, "um_media"))
	require.NotContains(t, dump(t, s), "SECRET")
}

func TestUnsentMessageCannotBeEditedBack(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "old", TimestampMS: 100})
	_, _, err := s.MarkUnsent(ctx, "m1")
	require.NoError(t, err)
	require.NoError(t, s.EditMessage(ctx, "m1", "NEW-TEXT"))
	require.Empty(t, messages(t, s, "c1")[0].Body)
	// A late copy of the message does not bring the text back either.
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "NEW-TEXT", TimestampMS: 100})
	require.Empty(t, messages(t, s, "c1")[0].Body)
	react(t, s, "r1", "m1", "anna", "❤️", false)
	require.Zero(t, count(t, s, "um_reaction"))
}

func TestUnsentLeavesThePreview(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "keep", TimestampMS: 100})
	insert(t, s, Message{ID: "m2", ChatID: "c1", Body: "SECRET", TimestampMS: 200})
	require.Equal(t, "SECRET", chats(t, s)[0].Preview)
	_, _, err := s.MarkUnsent(ctx, "m2")
	require.NoError(t, err)
	require.Equal(t, "keep", chats(t, s)[0].Preview)
}

func TestRemoveUnsentDropsTheRowAndKeepsTheQuoteSayingSo(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "SECRET", TimestampMS: 100})
	insert(t, s, Message{ID: "m2", ChatID: "c1", Body: "reply", TimestampMS: 200})
	require.NoError(t, s.SetReplyTo(ctx, "m2", "m1"))
	react(t, s, "r1", "m1", "anna", "❤️", false)
	_, err := s.RemoveUnsent(ctx, "m1")
	require.NoError(t, err)
	got := annotated(t, s, "c1")
	require.Len(t, got, 1)
	require.Equal(t, &Quote{MessageID: "m1", Unsent: true}, got[0].ReplyTo)
	require.Zero(t, count(t, s, "um_reaction"))
	require.NotContains(t, dump(t, s), "SECRET")
}

func TestDeleteChatRemovesReactions(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "a", TimestampMS: 100})
	react(t, s, "r1", "m1", "anna", "❤️", false)
	_, err := s.DeleteChat(ctx, "c1")
	require.NoError(t, err)
	require.Zero(t, count(t, s, "um_reaction"))
}

func TestFreedPagesAreOverwritten(t *testing.T) {
	s := open(t)
	var on int
	require.NoError(t, s.DB().QueryRow(ctx, "PRAGMA secure_delete").Scan(&on))
	require.Equal(t, 1, on, "erased text must not stay in free pages")
}

// dump is every text value in the database, as one string.
func dump(t *testing.T, s *Store) string {
	t.Helper()
	var all string
	for _, q := range []string{
		"SELECT COALESCE(group_concat(body || sender_name || reply_to), '') FROM um_message",
		"SELECT COALESCE(group_concat(name || path), '') FROM um_media",
		"SELECT COALESCE(group_concat(emoji || sender_name), '') FROM um_reaction",
		"SELECT COALESCE(group_concat(preview || name), '') FROM um_chat",
	} {
		var part string
		require.NoError(t, s.DB().QueryRow(ctx, q).Scan(&part))
		all += part
	}
	return all
}

func TestUpgradeFromVersion4KeepsMessages(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	db := openOld(t, path, "testdata/v4")
	_, err := db.Exec(ctx, `
		INSERT INTO um_message (id, chat_id, sender_id, sender_name, body, status, timestamp_ms, from_me)
		VALUES ('m1', 'dm', 'bob', 'Bob', 'hi', '', 100, false)`)
	require.NoError(t, err)
	require.NoError(t, db.Close())

	s := openAt(t, path)
	got := annotated(t, s, "dm")
	require.Equal(t, []Message{{ID: "m1", ChatID: "dm", SenderID: "bob", SenderName: "Bob", Body: "hi", TimestampMS: 100}}, got)
	react(t, s, "r1", "m1", "anna", "❤️", false)
	require.Len(t, annotated(t, s, "dm")[0].Reactions, 1)
}

// plan returns the query plan of a statement, one line per step.
func plan(t *testing.T, s *Store, query string) string {
	t.Helper()
	rows, err := s.DB().Query(ctx, "EXPLAIN QUERY PLAN "+query)
	require.NoError(t, err)
	defer rows.Close()
	var all string
	for rows.Next() {
		var id, parent, unused int
		var detail string
		require.NoError(t, rows.Scan(&id, &parent, &unused, &detail))
		all += detail + "\n"
	}
	require.NoError(t, rows.Err())
	return all
}

func TestRepliesAndReactionsOfAChatAreFoundByIndex(t *testing.T) {
	for name, s := range map[string]*Store{
		"new":      open(t),
		"upgraded": upgradedFromV4(t),
	} {
		require.NotContains(t, plan(t, s, "UPDATE um_message SET reply_gone = true WHERE reply_to = 'x'"), "SCAN", name)
		require.NotContains(t, plan(t, s, "DELETE FROM um_reaction WHERE chat_id = 'x'"), "SCAN", name)
	}
}

func upgradedFromV4(t *testing.T) *Store {
	t.Helper()
	path := filepath.Join(t.TempDir(), "um.db")
	require.NoError(t, openOld(t, path, "testdata/v4").Close())
	return openAt(t, path)
}
