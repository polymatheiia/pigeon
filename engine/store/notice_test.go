package store

import (
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"
)

// withNotice is a chat where a line of the app's own came after what Bob wrote.
func withNotice(t *testing.T) *Store {
	t.Helper()
	s := open(t)
	insert(t, s, Message{ID: "own", ChatID: "c1", Body: "hello", Status: "sent", TimestampMS: 100, FromMe: true})
	insert(t, s, Message{ID: "bob", ChatID: "c1", SenderName: "Bob", Body: "hi", TimestampMS: 200})
	insert(t, s, Message{ID: "key", ChatID: "c1", Body: "changed", TimestampMS: 4_000_000_000, Notice: NoticeKeyChanged})
	return s
}

func TestANoticeIsInTheThread(t *testing.T) {
	s := withNotice(t)
	got := messages(t, s, "c1")
	require.Len(t, got, 3)
	require.Equal(t, NoticeKeyChanged, got[2].Notice)
	require.Empty(t, got[1].Notice)
}

func TestANoticeNeitherMovesTheChatNorBecomesItsPreview(t *testing.T) {
	s := withNotice(t)
	require.Equal(t, "hi", chats(t, s)[0].Preview)
	require.EqualValues(t, 200, chats(t, s)[0].LastActivityMS)
}

func TestANoticeIsNothingToRead(t *testing.T) {
	s := withNotice(t)
	newest, err := s.NewestIncomingID(ctx, "c1")
	require.NoError(t, err)
	require.Equal(t, "bob", newest)
	last, err := s.LastIncomingMS(ctx, "c1")
	require.NoError(t, err)
	require.EqualValues(t, 200, last)

	_, err = s.SetUnread(ctx, "c1", true)
	require.NoError(t, err)
	changed, err := s.MarkReadUpTo(ctx, "c1", "bob")
	require.NoError(t, err)
	require.True(t, changed)
}

func TestANoticeIsNotTheOldestUnseen(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "key", ChatID: "c1", Body: "changed", TimestampMS: 100, Notice: NoticeKeyChanged})
	insert(t, s, Message{ID: "bob", ChatID: "c1", Body: "hi", TimestampMS: 200})
	floor, ok, err := s.UnseenFloorMS(ctx, "c1", "")
	require.NoError(t, err)
	require.True(t, ok)
	require.EqualValues(t, 200, floor)
}

func TestANoticeIsNotInTheBackup(t *testing.T) {
	s := withNotice(t)
	months, err := s.ExportMonths(ctx)
	require.NoError(t, err)
	require.Equal(t, []ChatMonth{{"c1", "1970-01"}}, months)
	var ids []string
	require.NoError(t, s.ExportMessages(ctx, func(m MessageRow) error { ids = append(ids, m.ID); return nil }))
	require.Equal(t, []string{"own", "bob"}, ids)
}

func TestSearchDoesNotFindANotice(t *testing.T) {
	s := withNotice(t)
	var n int
	require.NoError(t, s.DB().QueryRow(ctx, "SELECT COUNT(*) FROM um_message_fts WHERE um_message_fts MATCH 'changed'").Scan(&n))
	require.Zero(t, n)
}

func TestUpgradeFromVersion21HasNoNotices(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	require.NoError(t, openOld(t, path, "testdata/v21").Close())
	require.Equal(t, schema(t, open(t)), schema(t, openAt(t, path)))
}
