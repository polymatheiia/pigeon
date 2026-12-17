package core

import (
	"strings"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// The library advertises how long a text may be and does not check it. A refusal
// from the network can count against the account, so the engine checks.
func TestTextLongerThanTheChatTakesIsRefused(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	chat := onlyChat(t, e)

	_, err := e.Send(ctx, chat.ID, strings.Repeat("a", 20001))
	require.ErrorIs(t, err, ErrTooLong)
	assert.Equal(t, 0, net.Attempts())

	_, err = e.Send(ctx, chat.ID, strings.Repeat("a", 20000))
	require.NoError(t, err)
}
