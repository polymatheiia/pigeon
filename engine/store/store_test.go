package store

import (
	"bytes"
	"context"
	"math"
	"os"
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"
)

var ctx = context.Background()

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
	require.NoError(t, s.UpsertMessage(ctx, m))
	require.NoError(t, s.UpsertMessage(ctx, m))
	require.Len(t, messages(t, s, "c1"), 1)
}

func TestRedeliveryKeepsStatus(t *testing.T) {
	s := open(t)
	m := Message{ID: "m1", ChatID: "c1", Body: "hi", TimestampMS: 100, Status: "sent"}
	require.NoError(t, s.UpsertMessage(ctx, m))
	m.Status = ""
	require.NoError(t, s.UpsertMessage(ctx, m))
	require.Equal(t, "sent", messages(t, s, "c1")[0].Status)
}

func TestMessageRoundTrip(t *testing.T) {
	s := open(t)
	m := Message{ID: "m1", ChatID: "c1", SenderID: "u1", SenderName: "Bob", Body: "hi",
		Status: "failed", TimestampMS: 100, FromMe: true}
	require.NoError(t, s.UpsertMessage(ctx, m))
	require.Equal(t, []Message{m}, messages(t, s, "c1"))
}

func TestOlderMessageKeepsPreview(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertMessage(ctx, Message{ID: "new", ChatID: "c1", Body: "new", TimestampMS: 200}))
	require.NoError(t, s.UpsertMessage(ctx, Message{ID: "old", ChatID: "c1", Body: "old", TimestampMS: 100}))
	got := chats(t, s)
	require.Equal(t, "new", got[0].Preview)
	require.EqualValues(t, 200, got[0].LastActivityMS)
}

func TestEditOfNewestMessageUpdatesPreview(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertMessage(ctx, Message{ID: "m1", ChatID: "c1", Body: "a", TimestampMS: 100}))
	require.NoError(t, s.UpsertMessage(ctx, Message{ID: "m1", ChatID: "c1", Body: "b", TimestampMS: 100}))
	require.Equal(t, "b", chats(t, s)[0].Preview)
}

func TestUpsertChatKeepsPreview(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "Bob", Network: "messenger", AccountID: "me1"}))
	require.NoError(t, s.UpsertMessage(ctx, Message{ID: "m1", ChatID: "c1", Body: "hi", TimestampMS: 100}))
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", IsGroup: true}))
	require.Equal(t, []Chat{{ID: "c1", Name: "Bob", Preview: "hi", Network: "messenger",
		AccountID: "me1", IsGroup: true, LastActivityMS: 100}}, chats(t, s))
}

func TestChatsNewestFirst(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertMessage(ctx, Message{ID: "m1", ChatID: "old", Body: "a", TimestampMS: 100}))
	require.NoError(t, s.UpsertMessage(ctx, Message{ID: "m2", ChatID: "new", Body: "b", TimestampMS: 200}))
	got := chats(t, s)
	require.Equal(t, []string{"new", "old"}, []string{got[0].ID, got[1].ID})
}

func TestMessagesPageOldestFirst(t *testing.T) {
	s := open(t)
	for i, id := range []string{"a", "b", "c", "d"} {
		require.NoError(t, s.UpsertMessage(ctx, Message{ID: id, ChatID: "c1", TimestampMS: int64(100 * (i + 1))}))
	}
	got, err := s.Messages(ctx, "c1", 400, 2)
	require.NoError(t, err)
	require.Len(t, got, 2)
	require.Equal(t, []string{"b", "c"}, []string{got[0].ID, got[1].ID})
}

func TestDeletedTextLeavesThePreview(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertMessage(ctx, Message{ID: "m1", ChatID: "c1", Body: "keep", TimestampMS: 100}))
	require.NoError(t, s.UpsertMessage(ctx, Message{ID: "m2", ChatID: "c1", Body: "unsent", TimestampMS: 200}))
	require.NoError(t, s.DeleteMessage(ctx, "m2"))
	require.Len(t, messages(t, s, "c1"), 1)
	require.Equal(t, "keep", chats(t, s)[0].Preview)
	require.NoError(t, s.DeleteMessage(ctx, "m1"))
	require.Empty(t, chats(t, s)[0].Preview)
}

func TestSetStatus(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertMessage(ctx, Message{ID: "m1", ChatID: "c1", TimestampMS: 100, Status: "pending"}))
	require.NoError(t, s.SetStatus(ctx, "m1", "sent"))
	require.Equal(t, "sent", messages(t, s, "c1")[0].Status)
}

func TestPendingBecomesUnknownOnOpen(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	s := openAt(t, path)
	require.NoError(t, s.UpsertMessage(ctx, Message{ID: "m1", ChatID: "c1", TimestampMS: 100, Status: "pending"}))
	require.NoError(t, s.UpsertMessage(ctx, Message{ID: "m2", ChatID: "c1", TimestampMS: 200, Status: "sent"}))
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
	require.NoError(t, s.UpsertMessage(ctx, Message{ID: "m1", ChatID: "c1", Body: marker, TimestampMS: 100}))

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
	require.NoError(t, s.UpsertMessage(ctx, Message{ID: "m1", ChatID: "c1", Body: "hi", TimestampMS: 100}))
	require.True(t, chats(t, s)[0].IsGroup)
}
