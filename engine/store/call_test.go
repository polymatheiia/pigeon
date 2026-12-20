package store

import (
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"
)

func TestACallEntryIsKeptWithItsMessage(t *testing.T) {
	s := open(t)
	call := &Call{Video: true, Missed: true}
	insert(t, s, Message{ID: "c1", ChatID: "chat", Body: "Missed video call", TimestampMS: 100, Call: call})
	insert(t, s, Message{ID: "m1", ChatID: "chat", Body: "hi", TimestampMS: 200})

	got := messages(t, s, "chat")
	require.Len(t, got, 2)
	require.Equal(t, call, got[0].Call)
	require.Nil(t, got[1].Call, "a text message has no call")
	one, found, err := s.Message(ctx, "c1")
	require.NoError(t, err)
	require.True(t, found)
	require.Equal(t, call, one.Call)
}

func TestARedeliveredCallTakesTheNewMarks(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "c1", ChatID: "chat", Body: "Incoming call", TimestampMS: 100, Call: &Call{Incoming: true}})
	insert(t, s, Message{ID: "c1", ChatID: "chat", Body: "Audio call (1:05)", TimestampMS: 100, Call: &Call{DurationMS: 65000}})
	require.Equal(t, &Call{DurationMS: 65000}, messages(t, s, "chat")[0].Call)
}

func TestACallEntryGoesWithItsMessage(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "c1", ChatID: "chat", Body: "Audio call", TimestampMS: 100, Call: &Call{}})
	_, err := s.DeleteMessage(ctx, "c1")
	require.NoError(t, err)
	require.Equal(t, 0, count(t, s, "um_call"))
}

func TestUpgradeFromVersion18KeepsMessagesWithoutACall(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	old := openOld(t, path, "testdata/v18")
	_, err := old.Exec(ctx, `INSERT INTO um_message (id, chat_id, sender_id, sender_name, body, status, timestamp_ms, from_me)
		VALUES ('m1', 'c1', 'u', 'Bob', 'hi', '', 5, false)`)
	require.NoError(t, err)
	require.NoError(t, old.Close())

	s := openAt(t, path)
	require.Equal(t, schema(t, open(t)), schema(t, s))
	got := messages(t, s, "c1")
	require.Len(t, got, 1)
	require.Nil(t, got[0].Call)
}

func TestDecliningACallStopsItRingingAndIsNotDoneTwice(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "c1", ChatID: "chat", Body: "Incoming call", TimestampMS: 100, Call: &Call{Incoming: true, Video: true}})
	insert(t, s, Message{ID: "c2", ChatID: "chat", Body: "Audio call", TimestampMS: 200, Call: &Call{DurationMS: 5000}})

	changed, err := s.DeclineCall(ctx, "c1")
	require.NoError(t, err)
	require.True(t, changed)
	require.Equal(t, &Call{Video: true, Declined: true}, messages(t, s, "chat")[0].Call)
	again, err := s.DeclineCall(ctx, "c1")
	require.NoError(t, err)
	require.False(t, again)
	over, err := s.DeclineCall(ctx, "c2")
	require.NoError(t, err)
	require.False(t, over, "a call that is not ringing is not touched")
}
