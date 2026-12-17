package instagram_test

import (
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"unifiedmessenger/engine/core"
	"unifiedmessenger/engine/fakenet"
)

func TestNoFetchWhenAChatAppears(t *testing.T) {
	a := newAccount(t)
	a.chat(t)
	time.Sleep(300 * time.Millisecond)
	assert.Zero(t, a.net.FetchCount("c1"))
}

func TestLoadOlderNeedsAStoredMessage(t *testing.T) {
	a := newAccount(t)
	a.net.AddChat("c1", fakenet.ChatSpec{Direct: true})
	chat := a.onlyChat(t)
	_, err := a.e.LoadOlder(ctx, chat.ID)
	assert.ErrorIs(t, err, core.ErrNothingStored)
	assert.Zero(t, a.net.FetchCount("c1"))
}

func TestLoadOlderPagesOneRequestPerCall(t *testing.T) {
	a := newAccount(t)
	chat := a.chat(t)
	atStart, err := a.e.LoadOlder(ctx, chat)
	require.NoError(t, err)
	assert.False(t, atStart)
	assert.Equal(t, 1, a.net.FetchCount("c1"))
	_, err = a.e.LoadOlder(ctx, chat)
	require.NoError(t, err)
	assert.Equal(t, 2, a.net.FetchCount("c1"))
	assert.Len(t, a.waitMessages(t, chat, 5), 5)

	times := a.net.FetchTimes()
	require.Len(t, times, 2)
	assert.GreaterOrEqual(t, times[1].Sub(times[0]), time.Second, "paced by the history delay")
}

func TestEndOfHistoryMakesNoMoreRequests(t *testing.T) {
	a := newAccount(t)
	chat := a.chat(t)
	a.net.EndHistory("c1")
	atStart, err := a.e.LoadOlder(ctx, chat)
	require.NoError(t, err)
	assert.False(t, atStart)
	atStart, err = a.e.LoadOlder(ctx, chat)
	require.NoError(t, err)
	assert.True(t, atStart)
	assert.Equal(t, 1, a.net.FetchCount("c1"))
}
