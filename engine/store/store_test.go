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

//go:embed testdata/*.sql testdata/v2/*.sql testdata/v3/*.sql testdata/v4/*.sql testdata/v13/*.sql testdata/v14/*.sql testdata/v15/*.sql testdata/v16/*.sql testdata/v17/*.sql testdata/v18/*.sql testdata/v19/*.sql testdata/v20/*.sql testdata/v21/*.sql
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
	got, err := s.Messages(ctx, chatID, math.MaxInt64, "", 100)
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
	got, err := s.Messages(ctx, "c1", 400, "", 2)
	require.NoError(t, err)
	require.Len(t, got, 2)
	require.Equal(t, []string{"b", "c"}, []string{got[0].ID, got[1].ID})
}

func TestDeletedTextLeavesThePreview(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "keep", TimestampMS: 100})
	insert(t, s, Message{ID: "m2", ChatID: "c1", Body: "unsent", TimestampMS: 200})
	_, err := s.DeleteMessage(ctx, "m2")
	require.NoError(t, err)
	require.Len(t, messages(t, s, "c1"), 1)
	require.Equal(t, "keep", chats(t, s)[0].Preview)
	_, err = s.DeleteMessage(ctx, "m1")
	require.NoError(t, err)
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

// openOld makes a database as the store left it at the version whose schema is in dir.
func openOld(t *testing.T, path, dir string) *dbutil.Database {
	t.Helper()
	db, err := OpenDB(path, testKey)
	require.NoError(t, err)
	t.Cleanup(func() { _ = db.Close() })
	old := dbutil.BuildUpgradeTable().WithFSPath(testdata, dir).Finish()
	require.NoError(t, db.Child("um_version", old, dbutil.NoopLogger).Upgrade(ctx))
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
	db := openOld(t, path, "testdata")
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
	_, err := s.DeleteChat(ctx, "c1")
	require.NoError(t, err)
	_, found, err := s.Chat(ctx, "c1")
	require.NoError(t, err)
	require.False(t, found)
	require.Empty(t, messages(t, s, "c1"))
	require.False(t, hasPerson(t, s, "c1"))
	require.Len(t, messages(t, s, "c2"), 1)
	require.True(t, hasPerson(t, s, "c2"))
	require.Equal(t, 1, count(t, s, "um_person"))
}

// cached stores a message with a 400-byte file and, unless path is empty,
// records it as fetched.
func cached(t *testing.T, s *Store, chatID, id, status, path string, usedMS int64) {
	t.Helper()
	insert(t, s, Message{ID: id, ChatID: chatID, Status: status, TimestampMS: 1,
		Media: &Media{Kind: "file", Name: "a.bin", MIME: "application/octet-stream", Size: 400, Ref: []byte("net-ref")}})
	if path != "" {
		require.True(t, setPath(t, s, id, path, 0, usedMS))
	}
}

func setPath(t *testing.T, s *Store, id, path string, size, usedMS int64) bool {
	t.Helper()
	found, err := s.SetMediaPath(ctx, id, path, size, usedMS)
	require.NoError(t, err)
	return found
}

func mediaPaths(t *testing.T, s *Store, chatID string) map[string]string {
	t.Helper()
	paths := map[string]string{}
	for _, m := range messages(t, s, chatID) {
		if m.Media != nil {
			paths[m.ID] = m.Media.Path
		}
	}
	return paths
}

func TestMediaRoundTrip(t *testing.T) {
	s := open(t)
	received := Message{ID: "m1", ChatID: "c1", Body: "Photo", TimestampMS: 100,
		Media: &Media{Kind: "photo", Name: "a.jpg", MIME: "image/jpeg", Size: 1234, Ref: []byte{0, 1, 2}}}
	sent := Message{ID: "m2", ChatID: "c1", Body: "b.pdf", TimestampMS: 200, FromMe: true,
		Media: &Media{Kind: "file", Name: "b.pdf", MIME: "application/pdf", Size: 5, Path: "/cache/b"}}
	text := Message{ID: "m3", ChatID: "c1", Body: "hi", TimestampMS: 300}
	for _, m := range []Message{received, sent, text} {
		insert(t, s, m)
	}
	require.Equal(t, []Message{received, sent, text}, messages(t, s, "c1"))
}

func TestAddMediaOnlyFillsAStoredMessage(t *testing.T) {
	s := open(t)
	message := Message{ID: "m1", ChatID: "c1", Body: "notice", TimestampMS: 100}
	insert(t, s, message)
	first := Media{Kind: "photo", Name: "a.jpg", MIME: "image/jpeg", Size: 5, Ref: []byte{1}}

	require.NoError(t, s.AddMedia(ctx, "m1", first))
	require.NoError(t, s.AddMedia(ctx, "m1", Media{Kind: "video", Name: "b.mp4", Ref: []byte{2}}))
	// A message that is gone, such as an unsent one, gets nothing.
	require.NoError(t, s.AddMedia(ctx, "m2", first))
	insert(t, s, Message{ID: "m2", ChatID: "c1", Body: "later", TimestampMS: 200})

	got := messages(t, s, "c1")
	require.Equal(t, &first, got[0].Media)
	require.Nil(t, got[1].Media)
}

func TestUpgradeFromVersion2KeepsMessages(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	db := openOld(t, path, "testdata/v2")
	_, err := db.Exec(ctx, `
		INSERT INTO um_chat (id, name, preview, network, account_id, is_group, last_activity_ms, unread)
		VALUES ('dm', 'Bob', 'hi', 'facebook', 'me', false, 100, true)`)
	require.NoError(t, err)
	_, err = db.Exec(ctx, `
		INSERT INTO um_message (id, chat_id, sender_id, sender_name, body, status, timestamp_ms, from_me)
		VALUES ('m1', 'dm', 'bob', 'Bob', 'hi', '', 100, false)`)
	require.NoError(t, err)
	require.NoError(t, db.Close())

	s := openAt(t, path)
	require.True(t, chat(t, s, "dm").Unread)
	require.Equal(t, []Message{{ID: "m1", ChatID: "dm", SenderID: "bob", SenderName: "Bob",
		Body: "hi", TimestampMS: 100}}, messages(t, s, "dm"))
	cached(t, s, "dm", "m2", "", "/cache/m2", 1)
	require.Equal(t, map[string]string{"m2": "/cache/m2"}, mediaPaths(t, s, "dm"))
}

func TestRedeliveryKeepsCachedPath(t *testing.T) {
	s := open(t)
	m := Message{ID: "m1", ChatID: "c1", TimestampMS: 100,
		Media: &Media{Kind: "photo", Name: "a.jpg", MIME: "image/jpeg", Size: 9, Ref: []byte{1}}}
	insert(t, s, m)
	require.True(t, setPath(t, s, "m1", "/cache/m1", 0, 500))
	insert(t, s, m)
	require.Equal(t, "/cache/m1", messages(t, s, "c1")[0].Media.Path)

	// A delivery that says nothing about the file does not forget it.
	insert(t, s, Message{ID: "m1", ChatID: "c1", TimestampMS: 100})
	want := *m.Media
	want.Path = "/cache/m1"
	require.Equal(t, &want, messages(t, s, "c1")[0].Media)
}

func TestRedeliveryKeepsDimensionsAndDuration(t *testing.T) {
	s := open(t)
	full := Media{Kind: "video", Name: "a.mp4", MIME: "video/mp4", Size: 9, Ref: []byte{1},
		MediaInfo: MediaInfo{Width: 640, Height: 480, DurationMS: 2500}}
	m := Message{ID: "m1", ChatID: "c1", TimestampMS: 100, Media: &full}
	insert(t, s, m)
	bare := full
	bare.MediaInfo = MediaInfo{}
	m.Media = &bare
	insert(t, s, m)

	require.Equal(t, &full, messages(t, s, "c1")[0].Media)
	got, found, err := s.Media(ctx, "m1")
	require.NoError(t, err)
	require.True(t, found)
	require.Equal(t, full, got)
}

func TestDeleteReturnsMediaPaths(t *testing.T) {
	s := open(t)
	cached(t, s, "c1", "m1", "", "/cache/m1", 1)
	cached(t, s, "c1", "m2", "", "/cache/m2", 1)
	cached(t, s, "c1", "unfetched", "", "", 0)
	cached(t, s, "c2", "other", "", "/cache/other", 1)
	insert(t, s, Message{ID: "text", ChatID: "c1", TimestampMS: 1})

	paths, err := s.DeleteMessage(ctx, "m1")
	require.NoError(t, err)
	require.Equal(t, []string{"/cache/m1"}, paths)
	require.Equal(t, 3, count(t, s, "um_media"))
	paths, err = s.DeleteMessage(ctx, "text")
	require.NoError(t, err)
	require.Empty(t, paths)

	paths, err = s.DeleteChat(ctx, "c1")
	require.NoError(t, err)
	require.Equal(t, []string{"/cache/m2"}, paths)
	require.Equal(t, 1, count(t, s, "um_media"))
	require.Equal(t, map[string]string{"other": "/cache/other"}, mediaPaths(t, s, "c2"))
}

func TestEvictRemovesOldestUsedFirst(t *testing.T) {
	s := open(t)
	cached(t, s, "c1", "m1", "", "/cache/m1", 300)
	cached(t, s, "c1", "m2", "", "/cache/m2", 100)
	cached(t, s, "c1", "m3", "", "/cache/m3", 200)
	cached(t, s, "c1", "unfetched", "", "", 0) // takes no room

	paths, err := s.EvictMedia(ctx, 1200)
	require.NoError(t, err)
	require.Empty(t, paths, "exactly at the limit")
	paths, err = s.EvictMedia(ctx, 1000)
	require.NoError(t, err)
	require.Equal(t, []string{"/cache/m2"}, paths)
	require.Equal(t, map[string]string{"m1": "/cache/m1", "m2": "", "m3": "/cache/m3", "unfetched": ""},
		mediaPaths(t, s, "c1"))
	paths, err = s.EvictMedia(ctx, 1000)
	require.NoError(t, err)
	require.Empty(t, paths)
}

func TestEvictSkipsPendingSends(t *testing.T) {
	s := open(t)
	cached(t, s, "c1", "pending", "pending", "/cache/pending", 1)
	cached(t, s, "c1", "failed", "failed", "/cache/failed", 2) // retried from this file
	cached(t, s, "c1", "sent", "sent", "/cache/sent", 3)
	cached(t, s, "c1", "received", "", "/cache/received", 4)

	// The skipped files still take room, so two others have to go.
	paths, err := s.EvictMedia(ctx, 1000)
	require.NoError(t, err)
	require.Equal(t, []string{"/cache/sent", "/cache/received"}, paths)
	paths, err = s.EvictMedia(ctx, 0)
	require.NoError(t, err)
	require.Empty(t, paths)
	require.Equal(t, map[string]string{"pending": "/cache/pending", "failed": "/cache/failed",
		"sent": "", "received": ""}, mediaPaths(t, s, "c1"))
	// What cannot be evicted is told, so that a cache over its limit does not go unnoticed.
	require.EqualValues(t, 800, s.CacheOverLimit())
	_, err = s.EvictMedia(ctx, 1000)
	require.NoError(t, err)
	require.Zero(t, s.CacheOverLimit())
}

func TestSetMediaPathKeepsSizeOnDisk(t *testing.T) {
	s := open(t)
	sticker := Message{ID: "m1", ChatID: "c1", TimestampMS: 1, Media: &Media{Kind: "photo", Ref: []byte("r")}}
	insert(t, s, sticker)
	require.True(t, setPath(t, s, "m1", "/cache/m1", 400, 1))
	require.EqualValues(t, 400, messages(t, s, "c1")[0].Media.Size)
	require.True(t, setPath(t, s, "m1", "/cache/m1", 0, 2))
	require.EqualValues(t, 400, messages(t, s, "c1")[0].Media.Size, "0 is not a size")

	// The network still says 0, but the file takes the same room as before.
	insert(t, s, sticker)
	require.EqualValues(t, 400, messages(t, s, "c1")[0].Media.Size)
	paths, err := s.EvictMedia(ctx, 399)
	require.NoError(t, err)
	require.Equal(t, []string{"/cache/m1"}, paths)

	// With nothing cached, the network's word is all there is.
	insert(t, s, sticker)
	require.Zero(t, messages(t, s, "c1")[0].Media.Size)
}

func TestSetMediaPathSaysWhetherTheFileIsKnown(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "text", ChatID: "c1", TimestampMS: 1})
	require.False(t, setPath(t, s, "text", "/cache/text", 1, 1))
	require.False(t, setPath(t, s, "nope", "/cache/nope", 1, 1))
	cached(t, s, "c1", "m1", "", "", 0)
	require.True(t, setPath(t, s, "m1", "/cache/m1", 400, 1))
	_, err := s.DeleteMessage(ctx, "m1")
	require.NoError(t, err)
	require.False(t, setPath(t, s, "m1", "/cache/m1", 400, 1), "unsent")
}

func TestRedeliveryKeepsLastUse(t *testing.T) {
	s := open(t)
	cached(t, s, "c1", "m1", "", "/cache/m1", 100)
	cached(t, s, "c1", "m2", "", "/cache/m2", 200)
	cached(t, s, "c1", "m3", "", "/cache/m3", 300)
	// Once without a path, and once with the one already stored.
	for id, path := range map[string]string{"m1": "", "m2": "/cache/m2"} {
		insert(t, s, Message{ID: id, ChatID: "c1", TimestampMS: 1000,
			Media: &Media{Kind: "file", Size: 400, Path: path}})
	}
	for _, want := range []string{"/cache/m1", "/cache/m2"} {
		paths, err := s.EvictMedia(ctx, 800)
		require.NoError(t, err)
		require.Equal(t, []string{want}, paths)
		cached(t, s, "c1", "new-"+want, "", "/new"+want, 400)
	}
}

func TestRedeliveryWithAPathKeepsSizeOnDisk(t *testing.T) {
	s := open(t)
	sticker := Message{ID: "m1", ChatID: "c1", TimestampMS: 1, Media: &Media{Kind: "photo", Ref: []byte("r")}}
	insert(t, s, sticker)
	require.True(t, setPath(t, s, "m1", "/cache/m1", 400, 1))
	redeliver := func(path string, size int64) Media {
		media := Media{Kind: "photo", Path: path, Size: size}
		insert(t, s, Message{ID: "m1", ChatID: "c1", TimestampMS: 1, Media: &media})
		return *messages(t, s, "c1")[0].Media
	}

	require.EqualValues(t, 400, redeliver("/cache/m1", 0).Size, "same file, no size")
	require.EqualValues(t, 400, redeliver("/cache/m1", 9).Size, "same file, declared size")
	require.EqualValues(t, 400, redeliver("/cache/other", 0).Size, "0 is not a size")
	require.EqualValues(t, 9, redeliver("/cache/third", 9).Size, "another file has its own size")
}

func TestTouchMediaMakesViewedFilesTheNewest(t *testing.T) {
	s := open(t)
	cached(t, s, "c1", "viewed", "", "/cache/viewed", 1)
	cached(t, s, "c1", "unseen", "", "/cache/unseen", 2)
	cached(t, s, "c1", "gone", "", "", 0) // no file: nothing to touch

	require.NoError(t, s.TouchMedia(ctx, []string{"viewed", "gone", "nobody"}, 10))
	require.Equal(t, map[string]string{"viewed": "/cache/viewed", "unseen": "/cache/unseen", "gone": ""},
		mediaPaths(t, s, "c1"), "touching changes no path")

	// The viewed one was the oldest downloaded and is now the newest used.
	paths, err := s.EvictMedia(ctx, 400)
	require.NoError(t, err)
	require.Equal(t, []string{"/cache/unseen"}, paths)
	require.NoError(t, s.TouchMedia(ctx, nil, 11), "an empty list is fine")
}

func TestMessagesPageThroughSameMillisecond(t *testing.T) {
	s := open(t)
	// Five messages the network stamped alike, then one older.
	insert(t, s, Message{ID: "a", ChatID: "c1", TimestampMS: 100})
	for _, id := range []string{"b", "c", "d", "e", "f"} {
		insert(t, s, Message{ID: id, ChatID: "c1", TimestampMS: 200})
	}
	var seen []string
	beforeMS, beforeID := int64(math.MaxInt64), ""
	for {
		page, err := s.Messages(ctx, "c1", beforeMS, beforeID, 2)
		require.NoError(t, err)
		if len(page) == 0 {
			break
		}
		for i := len(page) - 1; i >= 0; i-- {
			seen = append(seen, page[i].ID)
		}
		beforeMS, beforeID = page[0].TimestampMS, page[0].ID
	}
	require.Equal(t, []string{"f", "e", "d", "c", "b", "a"}, seen, "no message is skipped at a page boundary")
}

func TestAbsorbUnknownSendRemovesTheOneThatArrived(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "local1", ChatID: "c1", Body: "hi", FromMe: true, Status: "unknown", TimestampMS: 1_000})
	insert(t, s, Message{ID: "local2", ChatID: "c1", Body: "hi", FromMe: true, Status: "unknown", TimestampMS: 2_000})
	insert(t, s, Message{ID: "other", ChatID: "c1", Body: "different", FromMe: true, Status: "unknown", TimestampMS: 2_000})
	insert(t, s, Message{ID: "failed", ChatID: "c1", Body: "hi", FromMe: true, Status: "failed", TimestampMS: 2_000})
	insert(t, s, Message{ID: "theirs", ChatID: "c1", Body: "hi", FromMe: false, TimestampMS: 2_000})
	insert(t, s, Message{ID: "old", ChatID: "c1", Body: "hi", FromMe: true, Status: "unknown", TimestampMS: -100_000})
	insert(t, s, Message{ID: "echo", ChatID: "c1", Body: "hi", FromMe: true, TimestampMS: 3_000})

	// The echo takes the place of one unknown send, the nearest in time.
	removed, err := s.AbsorbUnknownSend(ctx, "c1", "hi", 3_000, "echo", 60_000)
	require.NoError(t, err)
	require.Equal(t, "local2", removed)
	removed, err = s.AbsorbUnknownSend(ctx, "c1", "hi", 3_000, "echo", 60_000)
	require.NoError(t, err)
	require.Equal(t, "local1", removed)
	removed, err = s.AbsorbUnknownSend(ctx, "c1", "hi", 3_000, "echo", 60_000)
	require.NoError(t, err)
	require.Empty(t, removed, "a failed send, someone else's message and a far-off one stay")

	var ids []string
	for _, m := range messages(t, s, "c1") {
		ids = append(ids, m.ID)
	}
	require.ElementsMatch(t, []string{"other", "failed", "theirs", "old", "echo"}, ids)
}

func TestAbsorbUnknownSendLeavesFilesAlone(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "photo", ChatID: "c1", Body: "a.jpg", FromMe: true, Status: "unknown", TimestampMS: 1_000,
		Media: &Media{Kind: "photo"}})
	removed, err := s.AbsorbUnknownSend(ctx, "c1", "a.jpg", 1_500, "echo", 60_000)
	require.NoError(t, err)
	require.Empty(t, removed)
}

// A file with no network reference (one we sent, or one a restore brought back) cannot be fetched again.
func TestEvictKeepsFilesThatCannotBeFetchedAgain(t *testing.T) {
	s := open(t)
	cached(t, s, "c1", "received", "", "/cache/received", 5)
	insert(t, s, Message{ID: "sent", ChatID: "c1", Status: "sent", TimestampMS: 1,
		Media: &Media{Kind: "file", Name: "a.bin", MIME: "application/octet-stream", Size: 400}})
	require.True(t, setPath(t, s, "sent", "/cache/sent", 0, 1)) // the oldest
	paths, err := s.EvictMedia(ctx, 0)
	require.NoError(t, err)
	require.Equal(t, []string{"/cache/received"}, paths, "the only copy of a sent file stays")
	require.Equal(t, "/cache/sent", mediaPaths(t, s, "c1")["sent"])
}
