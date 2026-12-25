package core

import (
	"testing"
	"time"

	"github.com/stretchr/testify/require"
)

// Without the bridge's own timer, as for a restored message or a stopped account.
func TestAMessageWhoseTimeRanOutIsDeleted(t *testing.T) {
	defer func(every time.Duration) { expiryEvery = every }(expiryEvery)
	expiryEvery = 10 * time.Millisecond
	e, net, _ := loggedIn(t)
	defer e.Close() // before expiryEvery is put back
	net.Deliver("c1", "m1", "bob", "goes")
	net.Deliver("c1", "m2", "bob", "stays")
	chatID := onlyChat(t, e).ID
	require.Eventually(t, func() bool { return len(messages(t, e, chatID)) == 2 }, 5*time.Second, 10*time.Millisecond)
	for _, m := range messages(t, e, chatID) {
		if m.Body == "goes" {
			require.NoError(t, e.st.SetTimed(ctx, m.ID, 1))
		}
	}
	require.Eventually(t, func() bool {
		list := messages(t, e, chatID)
		return len(list) == 1 && list[0].Body == "stays"
	}, 5*time.Second, 10*time.Millisecond)
}

// expired delivers two messages whose time has run out, m1 first.
func expired(t *testing.T) (e *Engine, chatID string) {
	t.Helper()
	e, net, _ := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "stuck")
	net.Deliver("c1", "m2", "bob", "goes")
	chatID = onlyChat(t, e).ID
	require.Eventually(t, func() bool { return len(messages(t, e, chatID)) == 2 }, 5*time.Second, 10*time.Millisecond)
	for _, m := range messages(t, e, chatID) {
		require.NoError(t, e.st.SetTimed(ctx, m.ID, 1))
	}
	return e, chatID
}

func bodies(t *testing.T, e *Engine, chatID string) (out []string) {
	for _, m := range messages(t, e, chatID) {
		out = append(out, m.Body)
	}
	return out
}

func TestOneMessageThatCannotBeDeletedDoesNotKeepTheOthers(t *testing.T) {
	e, chatID := expired(t)
	// A trigger takes no parameters.
	_, err := e.db.Exec(ctx, `CREATE TRIGGER stuck BEFORE DELETE ON um_message WHEN old.body = 'stuck' BEGIN SELECT RAISE(ABORT, 'cannot'); END`)
	require.NoError(t, err)
	require.ErrorContains(t, e.expireNow(ctx), "cannot")
	require.Equal(t, []string{"stuck"}, bodies(t, e, chatID))
}

func TestMessagesExpireAlthoughTheTimersCannotBeTaken(t *testing.T) {
	e, chatID := expired(t)
	_, err := e.db.Exec(ctx, "DROP TABLE disappearing_message")
	require.NoError(t, err)
	require.Error(t, e.expireNow(ctx))
	require.Empty(t, bodies(t, e, chatID))
}
