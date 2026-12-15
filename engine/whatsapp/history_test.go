package whatsapp_test

import (
	"fmt"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"unifiedmessenger/engine/core"
	"unifiedmessenger/engine/fakewa"
	"unifiedmessenger/engine/whatsapp"
)

// historyAccount is a linked account whose requests for older history are paced
// by one second.
func historyAccount(t *testing.T) *account {
	t.Helper()
	a := &account{net: fakewa.New(), dir: t.TempDir(), events: &events{}}
	e, err := core.Open(ctx, core.Config{
		DataDir: a.dir, Key: make([]byte, 32), Network: a.net, Sink: a.events.add,
		Profile: whatsapp.Profile("whatsapp1"), ConnectWindow: time.Millisecond, HistoryDelaySeconds: 1,
	})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	a.e = e
	require.NoError(t, a.net.AddLogin(ctx))
	return a
}

// history is what the phone handed over: "h0" the oldest.
func history(n int) []string {
	var texts []string
	for i := range n {
		texts = append(texts, fmt.Sprintf("h%d", i))
	}
	return texts
}

// openChat makes the chat the way the connector does for a conversation the phone
// handed over, and waits for it to hold what it will hold.
func (a *account) openChat(t *testing.T, chatID string, want int) string {
	t.Helper()
	a.net.AddChat(chatID, fakewa.ChatSpec{Direct: true})
	var id string
	require.Eventually(t, func() bool {
		chats, err := a.e.Chats(ctx)
		if err != nil || len(chats) != 1 {
			return false
		}
		id = chats[0].ID
		list, err := a.e.Messages(ctx, id, 0, "")
		return err == nil && len(list) == want
	}, 5*time.Second, 10*time.Millisecond)
	return id
}

// bodies returns every stored message of the chat, oldest first, through all
// its pages.
func (a *account) bodies(t *testing.T, chatID string) []string {
	t.Helper()
	var bodies []string
	var beforeMS int64
	var beforeID string
	for {
		list, err := a.e.Messages(ctx, chatID, beforeMS, beforeID)
		require.NoError(t, err)
		if len(list) == 0 {
			return bodies
		}
		for i := len(list) - 1; i >= 0; i-- {
			bodies = append([]string{list[i].Body}, bodies...)
		}
		beforeMS, beforeID = list[0].TimestampMS, list[0].ID
	}
}

func TestNewChatShowsItsNewestThirtyMessages(t *testing.T) {
	a := historyAccount(t)
	a.net.SeedHistory("c1", history(45)...)
	id := a.openChat(t, "c1", 30)
	bodies := a.bodies(t, id)
	assert.Equal(t, "h15", bodies[0], "the oldest of the newest thirty")
	assert.Equal(t, "h44", bodies[29])
	assert.NotContains(t, bodies, "h14")
	assert.Equal(t, 1, a.net.FetchCount("c1"))
}

func TestLoadOlderPagesTheRest(t *testing.T) {
	a := historyAccount(t)
	a.net.SeedHistory("c1", history(45)...)
	id := a.openChat(t, "c1", 30)

	atStart, err := a.e.LoadOlder(ctx, id)
	require.NoError(t, err)
	assert.False(t, atStart)
	bodies := a.bodies(t, id)
	require.Len(t, bodies, 45)
	assert.Equal(t, "h0", bodies[0])
	assert.Equal(t, "h44", bodies[44])

	atStart, err = a.e.LoadOlder(ctx, id)
	require.NoError(t, err)
	assert.True(t, atStart, "the pages are all there")
	assert.Equal(t, 2, a.net.FetchCount("c1"), "the end of history is known without asking")
}

func TestLoadOlderMakesOneRequestPerCall(t *testing.T) {
	a := historyAccount(t)
	a.net.SeedHistory("c1", history(100)...)
	id := a.openChat(t, "c1", 30)
	before := a.net.FetchCount("c1")

	started := time.Now()
	for i := 1; i <= 2; i++ {
		atStart, err := a.e.LoadOlder(ctx, id)
		require.NoError(t, err)
		assert.False(t, atStart)
		assert.Equal(t, before+i, a.net.FetchCount("c1"))
	}
	// Two requests, the second one second after the first.
	assert.GreaterOrEqual(t, time.Since(started), time.Second)
	assert.Len(t, a.bodies(t, id), 90)
}

func TestHistoryNeedsNoMessageToStart(t *testing.T) {
	a := historyAccount(t)
	// The chat is made with nothing in it: the sync has no message of it yet.
	a.net.SeedHistory("c1")
	a.net.AddChat("c1", fakewa.ChatSpec{Direct: true})
	require.Eventually(t, func() bool {
		chats, err := a.e.Chats(ctx)
		return err == nil && len(chats) == 1
	}, 5*time.Second, 10*time.Millisecond)
	chats, err := a.e.Chats(ctx)
	require.NoError(t, err)
	a.net.SeedHistory("c1", history(5)...)

	atStart, err := a.e.LoadOlder(ctx, chats[0].ID)
	require.NoError(t, err, "WhatsApp's history needs no stored message to start from")
	assert.False(t, atStart)
	assert.Len(t, a.bodies(t, chats[0].ID), 5)
}

func TestNoRequestToThePhoneForOlderHistory(t *testing.T) {
	a := historyAccount(t)
	a.net.SeedHistory("c1", history(45)...)
	id := a.openChat(t, "c1", 30)
	a.net.EndHistory("c1")

	_, err := a.e.LoadOlder(ctx, id)
	require.NoError(t, err)
	atStart, err := a.e.LoadOlder(ctx, id)
	require.NoError(t, err)
	assert.True(t, atStart)
	fetched := a.net.FetchCount("c1")
	// Nothing runs by itself either.
	time.Sleep(2500 * time.Millisecond)
	assert.Equal(t, fetched, a.net.FetchCount("c1"))
}
