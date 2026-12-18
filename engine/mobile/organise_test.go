package mobile

import (
	"testing"
	"time"

	"github.com/stretchr/testify/require"
)

func TestSearchAllReturnsJSONHits(t *testing.T) {
	s, _, _, chatID := loggedInWithChat(t)
	hits := viaJSON[[]object](t)(s.SearchAll("HELLO"))
	require.Len(t, hits, 1)
	require.Equal(t, "message", hits[0]["kind"])
	require.Equal(t, chatID, hits[0]["chatID"])
	empty := viaJSON[[]object](t)(s.SearchAll("zzz"))
	require.NotNil(t, empty)
	require.Empty(t, empty)
}

func TestPinSnoozeStateAsJSON(t *testing.T) {
	s, _, events, _ := loggedInWithChat(t)
	require.NoError(t, s.Pin("telegram", "t1", true))
	until := time.Now().Add(time.Hour).UnixMilli()
	require.NoError(t, s.Snooze("whatsapp", "w1", until))
	state := viaJSON[object](t)(s.OrganiseState())
	require.Equal(t, []any{object{"network": "telegram", "chatID": "t1"}}, state["pinned"])
	snoozed := state["snoozed"].([]any)
	require.Len(t, snoozed, 1)
	require.EqualValues(t, until, snoozed[0].(object)["untilMS"])
	found := false
	for _, p := range events.all() {
		found = found || p == `{"type":"organise","chatID":"t1","messageID":"","status":"","detail":""}`
	}
	require.True(t, found, events.all())
	require.NoError(t, s.Unsnooze("whatsapp", "w1"))
	require.NoError(t, s.Pin("telegram", "t1", false))
	state = viaJSON[object](t)(s.OrganiseState())
	require.Empty(t, state["pinned"])
	require.NotNil(t, state["snoozed"])
	require.Error(t, s.Snooze("whatsapp", "w1", 5), "the past")
}

func TestScheduleThroughTheSession(t *testing.T) {
	s, net, _, chatID := loggedInWithChat(t)
	at := time.Now().Add(time.Hour).UnixMilli()
	m := viaJSON[object](t)(s.Schedule(chatID, "later", at))
	require.Equal(t, "scheduled", m["state"])
	require.Equal(t, chatID, m["chatID"])
	list := viaJSON[[]object](t)(s.ScheduledMessages())
	require.Len(t, list, 1)
	next, err := s.NextDueMS()
	require.NoError(t, err)
	require.Equal(t, at, next)
	require.NoError(t, s.RunDue())
	require.Empty(t, net.Sent(), "not due")
	require.NoError(t, s.EditScheduled(m["id"].(string), "edited"))
	require.NoError(t, s.MoveScheduled(m["id"].(string), at+1000))
	_, err = s.SendScheduledNow(m["id"].(string))
	require.NoError(t, err)
	require.Equal(t, []string{"edited"}, net.Sent())
	require.Empty(t, viaJSON[[]object](t)(s.ScheduledMessages()))
	none, err := s.NextDueMS()
	require.NoError(t, err)
	require.Zero(t, none)
}

func TestScheduledNoticesAndCancel(t *testing.T) {
	s, _, _, chatID := loggedInWithChat(t)
	m := viaJSON[object](t)(s.Schedule(chatID, "later", time.Now().Add(time.Hour).UnixMilli()))
	notices := viaJSON[[]object](t)(s.ScheduledNotices())
	require.NotNil(t, notices)
	require.Empty(t, notices)
	require.NoError(t, s.CancelScheduled(m["id"].(string)))
	require.Error(t, s.CancelScheduled(m["id"].(string)))
	require.NoError(t, s.ScheduledNoticed("nothing"))
	reminders := viaJSON[[]object](t)(s.DueReminders())
	require.NotNil(t, reminders)
	require.NoError(t, s.Reminded("telegram", "t1"))
}

// viaJSON decodes the result of a call that returns JSON and an error.
func viaJSON[T any](t *testing.T) func(string, error) T {
	return func(payload string, err error) T {
		t.Helper()
		return decode[T](t, payload, err)
	}
}
