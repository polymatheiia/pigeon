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
