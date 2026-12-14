package store

import (
	"bytes"
	"context"
	"embed"
	"math"
	"os"
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"
	"go.mau.fi/util/dbutil"
)

var ctx = context.Background()

//go:embed testdata/*.sql
var testdata embed.FS

var testKey = bytes.Repeat([]byte{7}, 32)

func openAt(t *testing.T, path string) *Store {
	t.Helper()
	db, err := OpenDB(path, testKey)
	require.NoError(t, err)
	t.Cleanup(func() { _ = db.Close() })
	s, err := Open(ctx, db)
	require.NoError(t, err)
	return s
}

func open(t *testing.T) *Store {
	t.Helper()
	return openAt(t, filepath.Join(t.TempDir(), "um.db"))
}

func messages(t *testing.T, s *Store, chatID string) []Message {
	t.Helper()
	got, err := s.Messages(ctx, chatID, math.MaxInt64, 100)
	require.NoError(t, err)
	return got
}

func chats(t *testing.T, s *Store) []Chat {
	t.Helper()
	got, err := s.Chats(ctx)
	require.NoError(t, err)
	return got
}

func TestRedeliveryMakesOneRow(t *testing.T) {
	s := open(t)
	m := Message{ID: "m1", ChatID: "c1", Body: "hi", TimestampMS: 100}
	insert(t, s, m)
	insert(t, s, m)
	require.Len(t, messages(t, s, "c1"), 1)
}

func TestRedeliveryKeepsStatus(t *testing.T) {
	s := open(t)
	m := Message{ID: "m1", ChatID: "c1", Body: "hi", TimestampMS: 100, Status: "sent"}
	insert(t, s, m)
	m.Status = ""
	insert(t, s, m)
	require.Equal(t, "sent", messages(t, s, "c1")[0].Status)
}

func TestMessageRoundTrip(t *testing.T) {
	s := open(t)
	m := Message{ID: "m1", ChatID: "c1", SenderID: "u1", SenderName: "Bob", Body: "hi",
		Status: "failed", TimestampMS: 100, FromMe: true}
	insert(t, s, m)
	require.Equal(t, []Message{m}, messages(t, s, "c1"))
}

func TestOlderMessageKeepsPreview(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "new", ChatID: "c1", Body: "new", TimestampMS: 200})
	insert(t, s, Message{ID: "old", ChatID: "c1", Body: "old", TimestampMS: 100})
	got := chats(t, s)
	require.Equal(t, "new", got[0].Preview)
	require.EqualValues(t, 200, got[0].LastActivityMS)
}

func TestEditOfNewestMessageUpdatesPreview(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "a", TimestampMS: 100})
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "b", TimestampMS: 100})
	require.Equal(t, "b", chats(t, s)[0].Preview)
}

func TestUpsertChatKeepsPreview(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "Bob", Network: "messenger", AccountID: "me1"}))
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "hi", TimestampMS: 100})
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", IsGroup: true}))
	require.Equal(t, []Chat{{ID: "c1", Name: "Bob", Preview: "hi", Network: "messenger",
		AccountID: "me1", IsGroup: true, LastActivityMS: 100}}, chats(t, s))
}

func TestChatsNewestFirst(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "old", Body: "a", TimestampMS: 100})
	insert(t, s, Message{ID: "m2", ChatID: "new", Body: "b", TimestampMS: 200})
	got := chats(t, s)
	require.Equal(t, []string{"new", "old"}, []string{got[0].ID, got[1].ID})
}

func TestMessagesPageOldestFirst(t *testing.T) {
	s := open(t)
	for i, id := range []string{"a", "b", "c", "d"} {
		insert(t, s, Message{ID: id, ChatID: "c1", TimestampMS: int64(100 * (i + 1))})
	}
	got, err := s.Messages(ctx, "c1", 400, 2)
	require.NoError(t, err)
	require.Len(t, got, 2)
	require.Equal(t, []string{"b", "c"}, []string{got[0].ID, got[1].ID})
}

func TestDeletedTextLeavesThePreview(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "keep", TimestampMS: 100})
	insert(t, s, Message{ID: "m2", ChatID: "c1", Body: "unsent", TimestampMS: 200})
	require.NoError(t, s.DeleteMessage(ctx, "m2"))
	require.Len(t, messages(t, s, "c1"), 1)
	require.Equal(t, "keep", chats(t, s)[0].Preview)
	require.NoError(t, s.DeleteMessage(ctx, "m1"))
	require.Empty(t, chats(t, s)[0].Preview)
}

func TestSetStatus(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", TimestampMS: 100, Status: "pending"})
	require.NoError(t, s.SetStatus(ctx, "m1", "sent"))
	require.Equal(t, "sent", messages(t, s, "c1")[0].Status)
}

func TestPendingBecomesUnknownOnOpen(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	s := openAt(t, path)
	insert(t, s, Message{ID: "m1", ChatID: "c1", TimestampMS: 100, Status: "pending"})
	insert(t, s, Message{ID: "m2", ChatID: "c1", TimestampMS: 200, Status: "sent"})
	got := messages(t, openAt(t, path), "c1")
	require.Equal(t, "unknown", got[0].Status)
	require.Equal(t, "sent", got[1].Status)
}

func TestKeyLength(t *testing.T) {
	_, err := OpenDB(filepath.Join(t.TempDir(), "um.db"), bytes.Repeat([]byte{7}, 31))
	require.Error(t, err)
}

func TestWrongKeyFails(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	db, err := OpenDB(path, testKey)
	require.NoError(t, err)
	_, err = Open(ctx, db)
	require.NoError(t, err)
	require.NoError(t, db.Close())

	wrong := bytes.Repeat([]byte{8}, 32)
	other, err := OpenDB(path, wrong)
	if err == nil {
		defer other.Close()
		_, err = Open(ctx, other)
	}
	require.Error(t, err)
	require.NotContains(t, err.Error(), "0808", "the error must not carry the key")
}

func TestNoPlaintextOnDisk(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	s := openAt(t, path)
	const marker = "PLAINTEXT-MARKER-5c1f"
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: marker, TimestampMS: 100})

	wal, err := os.ReadFile(path + "-wal")
	require.NoError(t, err)
	require.NotEmpty(t, wal, "the write must be in the WAL for this check to mean anything")
	main, err := os.ReadFile(path)
	require.NoError(t, err)
	require.NotContains(t, string(wal), marker)
	require.NotContains(t, string(main), marker)
	require.False(t, bytes.HasPrefix(main, []byte("SQLite format")))
}

func TestMessageDoesNotUnmakeAGroup(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", IsGroup: true}))
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "hi", TimestampMS: 100})
	require.True(t, chats(t, s)[0].IsGroup)
}

// openV1 makes a database as the store at version 1 left it.
func openV1(t *testing.T, path string) *dbutil.Database {
	t.Helper()
	db, err := OpenDB(path, testKey)
	require.NoError(t, err)
	t.Cleanup(func() { _ = db.Close() })
	v1 := dbutil.BuildUpgradeTable().WithFSPath(testdata, "testdata").Finish()
	require.NoError(t, db.Child("um_version", v1, dbutil.NoopLogger).Upgrade(ctx))
	return db
}

func hasPerson(t *testing.T, s *Store, chatID string) bool {
	t.Helper()
	_, found, err := s.Person(ctx, NetworkMessenger, chatID)
	require.NoError(t, err)
	return found
}

func chat(t *testing.T, s *Store, chatID string) Chat {
	t.Helper()
	c, found, err := s.Chat(ctx, chatID)
	require.NoError(t, err)
	require.True(t, found)
	return c
}

func count(t *testing.T, s *Store, table string) (n int) {
	t.Helper()
	require.NoError(t, s.DB().QueryRow(ctx, "SELECT COUNT(*) FROM "+table).Scan(&n))
	return
}

func insert(t *testing.T, s *Store, m Message) bool {
	t.Helper()
	inserted, err := s.UpsertMessage(ctx, m)
	require.NoError(t, err)
	return inserted
}

func TestUpgradeFromVersion1KeepsChats(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	db := openV1(t, path)
	_, err := db.Exec(ctx, `
		INSERT INTO um_chat (id, name, preview, network, account_id, is_group, last_activity_ms)
		VALUES ('dm', 'Bob', 'hi', 'facebook', 'me', false, 100), ('grp', 'Team', '', 'facebook', 'me', true, 50)`)
	require.NoError(t, err)
	_, err = db.Exec(ctx, `
		INSERT INTO um_message (id, chat_id, sender_id, sender_name, body, status, timestamp_ms, from_me)
		VALUES ('m1', 'dm', 'bob', 'Bob', 'hi', '', 100, false)`)
	require.NoError(t, err)
	require.NoError(t, db.Close())

	s := openAt(t, path)
	require.Len(t, chats(t, s), 2)
	require.Len(t, messages(t, s, "dm"), 1)
	for _, id := range []string{"dm", "grp"} {
		require.False(t, chat(t, s, id).Unread)
		require.False(t, chat(t, s, id).Request)
	}
	require.True(t, hasPerson(t, s, "dm"))
	require.False(t, hasPerson(t, s, "grp"))
}

func TestUpsertMessageSaysWhetherItIsNew(t *testing.T) {
	s := open(t)
	m := Message{ID: "m1", ChatID: "c1", TimestampMS: 1}
	require.True(t, insert(t, s, m))
	require.False(t, insert(t, s, m))
}

func TestUnreadAndRequestSurviveAChatUpdate(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "Bob"}))
	changed, err := s.SetUnread(ctx, "c1", true)
	require.NoError(t, err)
	require.True(t, changed)
	changed, err = s.SetUnread(ctx, "c1", true)
	require.NoError(t, err)
	require.False(t, changed, "already unread")
	require.NoError(t, s.SetRequest(ctx, "c1", true))
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "Bobby"}))
	got := chats(t, s)[0]
	require.True(t, got.Unread)
	require.True(t, got.Request)
}

func TestMarkReadUpToKeepsNewerMessagesUnread(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "a", ChatID: "c1", TimestampMS: 1})
	insert(t, s, Message{ID: "b", ChatID: "c1", TimestampMS: 2})
	_, err := s.SetUnread(ctx, "c1", true)
	require.NoError(t, err)

	changed, err := s.MarkReadUpTo(ctx, "c1", "a")
	require.NoError(t, err)
	require.False(t, changed)
	require.True(t, chat(t, s, "c1").Unread)

	changed, err = s.MarkReadUpTo(ctx, "c1", "b")
	require.NoError(t, err)
	require.True(t, changed)
	require.False(t, chat(t, s, "c1").Unread)

	_, err = s.SetUnread(ctx, "c1", true)
	require.NoError(t, err)
	changed, err = s.MarkReadUpTo(ctx, "c1", "nope")
	require.NoError(t, err)
	require.False(t, changed)
}

func TestOwnNewerMessageDoesNotBlockReading(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "a", ChatID: "c1", TimestampMS: 1})
	insert(t, s, Message{ID: "b", ChatID: "c1", TimestampMS: 2, FromMe: true})
	_, err := s.SetUnread(ctx, "c1", true)
	require.NoError(t, err)
	changed, err := s.MarkReadUpTo(ctx, "c1", "a")
	require.NoError(t, err)
	require.True(t, changed)
}

func TestGroupHasNoPerson(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "grp", IsGroup: true}))
	require.False(t, hasPerson(t, s, "grp"))

	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1"}))
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1"}))
	require.Equal(t, 1, count(t, s, "um_person"), "one person, once")
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", IsGroup: true}))
	require.False(t, hasPerson(t, s, "c1"))
	require.Zero(t, count(t, s, "um_person"))
}

func TestDeleteChatRemovesEverything(t *testing.T) {
	s := open(t)
	for _, id := range []string{"c1", "c2"} {
		require.NoError(t, s.UpsertChat(ctx, Chat{ID: id}))
		insert(t, s, Message{ID: "m-" + id, ChatID: id, TimestampMS: 1})
	}
	require.NoError(t, s.DeleteChat(ctx, "c1"))
	_, found, err := s.Chat(ctx, "c1")
	require.NoError(t, err)
	require.False(t, found)
	require.Empty(t, messages(t, s, "c1"))
	require.False(t, hasPerson(t, s, "c1"))
	require.Len(t, messages(t, s, "c2"), 1)
	require.True(t, hasPerson(t, s, "c2"))
	require.Equal(t, 1, count(t, s, "um_person"))
}
