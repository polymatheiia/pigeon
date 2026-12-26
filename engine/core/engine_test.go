package core

import (
	"context"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"maunium.net/go/mautrix/bridgev2/status"

	"pigeon/engine/fakenet"
	"pigeon/engine/localmatrix"
	"pigeon/engine/store"
)

var ctx = context.Background()

type sink struct {
	mu     sync.Mutex
	events []localmatrix.Event
}

func (s *sink) add(e localmatrix.Event) {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.events = append(s.events, e)
}

func (s *sink) has(want localmatrix.Event) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, e := range s.events {
		if e == want {
			return true
		}
	}
	return false
}

func open(t *testing.T, dir string, net *fakenet.Network, s *sink) *Engine {
	t.Helper()
	cfg := Config{DataDir: dir, Key: make([]byte, 32), Network: net, ConnectWindow: time.Millisecond}
	if s != nil {
		cfg.Sink = s.add
	}
	e, err := Open(ctx, cfg)
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	return e
}

func loggedIn(t *testing.T) (*Engine, *fakenet.Network, string) {
	t.Helper()
	dir, net := t.TempDir(), fakenet.New()
	e := open(t, dir, net, nil)
	require.NoError(t, net.AddLogin(ctx))
	return e, net, dir
}

func onlyChat(t *testing.T, e *Engine) store.Chat {
	t.Helper()
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	require.Len(t, chats, 1)
	return chats[0]
}

func messages(t *testing.T, e *Engine, chatID string) []store.Message {
	t.Helper()
	list, err := e.Messages(ctx, chatID, 0, "")
	require.NoError(t, err)
	return list
}

// sendTo delivers one incoming message to create the chat, then sends text.
func sendTo(t *testing.T, e *Engine, net *fakenet.Network, text string) store.Message {
	t.Helper()
	net.Deliver("c1", "m1", "bob", "hi")
	chatID := onlyChat(t, e).ID
	messageID, err := e.Send(ctx, chatID, text)
	require.NoError(t, err)
	for _, m := range messages(t, e, chatID) {
		if m.ID == messageID {
			return m
		}
	}
	t.Fatalf("sent message %s is not stored", messageID)
	return store.Message{}
}

func TestIncomingAppears(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	chat := onlyChat(t, e)
	require.Equal(t, "hi", chat.Preview)
	require.Equal(t, "c1", chat.Name)
	require.Equal(t, "fake", chat.Network)
	require.Equal(t, "bob", messages(t, e, chat.ID)[0].SenderName)
}

func TestSendReachesNetwork(t *testing.T) {
	e, net, _ := loggedIn(t)
	m := sendTo(t, e, net, "yo")
	require.Equal(t, []string{"yo"}, net.Sent())
	require.Equal(t, "sent", m.Status)
	require.True(t, m.FromMe)
}

func TestSendToUnknownChat(t *testing.T) {
	e, net, _ := loggedIn(t)
	_, err := e.Send(ctx, "!nope:local", "yo")
	require.ErrorIs(t, err, ErrUnknownChat)
	require.Empty(t, net.Sent())
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	require.Empty(t, chats)
}

func TestBangTextIsSentNotRun(t *testing.T) {
	e, net, _ := loggedIn(t)
	sendTo(t, e, net, "!bridge logout")
	require.Equal(t, []string{"!bridge logout"}, net.Sent())
	require.NotNil(t, e.br.GetCachedUserLoginByID("self"))
}

func TestFailedSendNotRetried(t *testing.T) {
	e, net, dir := loggedIn(t)
	net.FailSends(true)
	require.Equal(t, "failed", sendTo(t, e, net, "yo").Status)
	net.FailSends(false)
	e.Close()
	open(t, dir, net, nil)
	time.Sleep(200 * time.Millisecond)
	require.Empty(t, net.Sent())
}

func TestUncertainSendShowsUnknown(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.TimeoutSends(true)
	require.Equal(t, "unknown", sendTo(t, e, net, "yo").Status)
}

func TestRestartKeepsOneCopy(t *testing.T) {
	e, net, dir := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	e.Close()
	e = open(t, dir, net, nil)
	net.Deliver("c1", "m1", "bob", "hi")
	require.Len(t, messages(t, e, onlyChat(t, e).ID), 1)
}

func TestOwnMessageStaysOwnAfterReopen(t *testing.T) {
	e, net, dir := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	e.Close()
	e = open(t, dir, net, nil)
	net.DeliverOwn("c1", "m2", "from my laptop")
	list := messages(t, e, onlyChat(t, e).ID)
	require.Len(t, list, 2)
	require.True(t, list[1].FromMe)
}

func TestMarkReadSendsReceipt(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	net.DeliverOwn("c1", "m2", "mine")
	require.NoError(t, e.MarkRead(ctx, onlyChat(t, e).ID))
	require.Equal(t, []string{"m1"}, net.ReadReceipts())
	require.ErrorIs(t, e.MarkRead(ctx, "!nope:local"), ErrUnknownChat)
}

func TestBridgeStateReachesSink(t *testing.T) {
	net, s := fakenet.New(), &sink{}
	open(t, t.TempDir(), net, s)
	require.NoError(t, net.AddLogin(ctx))
	net.SetState(status.BridgeState{StateEvent: status.StateTransientDisconnect, Error: "fake-gone"})
	require.Eventually(t, func() bool {
		return s.has(localmatrix.Event{Type: "state", Status: "TRANSIENT_DISCONNECT", Detail: "fake-gone"})
	}, 5*time.Second, 10*time.Millisecond)
}

func TestLogsCarryNoMessageText(t *testing.T) {
	e, net, dir := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "marker-incoming-7f3a")
	_, err := e.Send(ctx, onlyChat(t, e).ID, "marker-outgoing-9c1e")
	require.NoError(t, err)
	net.FailSends(true)
	_, err = e.Send(ctx, onlyChat(t, e).ID, "marker-failed-2b8d")
	require.NoError(t, err)
	e.Close()
	logs, err := filepath.Glob(filepath.Join(dir, "masked*.log"))
	require.NoError(t, err)
	require.NotEmpty(t, logs)
	for _, path := range logs {
		data, err := os.ReadFile(path)
		require.NoError(t, err)
		require.NotEmpty(t, data)
		require.NotContains(t, string(data), "marker-")
	}
}

// Goroutines of the bridge can outlive Close and still log.
func TestNothingWrittenAfterClose(t *testing.T) {
	e, _, dir := loggedIn(t)
	e.Close()
	require.NoError(t, os.RemoveAll(dir))
	e.br.Log.Error().Msg("late")
	require.NoDirExists(t, dir)
}

// The bridge leaves goroutines behind that may still be in a query.
func TestCloseReleasesTheDatabase(t *testing.T) {
	for range 20 {
		e, _, _ := loggedIn(t)
		e.Close()
		require.Zero(t, e.db.RawDB.Stats().OpenConnections)
	}
}

func TestMarkReadSendsOneReceiptHoweverOftenTheChatIsOpened(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	chat := onlyChat(t, e).ID
	for range 5 {
		require.NoError(t, e.MarkRead(ctx, chat))
	}
	require.Equal(t, []string{"m1"}, net.ReadReceipts(), "one receipt for the same message")
	net.Deliver("c1", "m2", "bob", "again")
	require.NoError(t, e.MarkRead(ctx, chat))
	require.NoError(t, e.MarkRead(ctx, chat))
	require.Equal(t, []string{"m1", "m2"}, net.ReadReceipts(), "a new message gets its own")
}

func TestMarkReadFindsTheNewestIncomingBehindAPageOfMyOwnMessages(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.Deliver("c1", "in", "bob", "old question")
	for i := range 60 {
		net.DeliverOwn("c1", fmt.Sprintf("mine%02d", i), "reply")
	}
	require.NoError(t, e.MarkRead(ctx, onlyChat(t, e).ID))
	require.Equal(t, []string{"in"}, net.ReadReceipts())
}

// Nothing the app or its contract does can push an unbounded stream of messages at a network.
func TestSendsAreCappedPerMinuteAcrossChats(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	for i := range sendsPerMinute {
		_, err := e.Send(ctx, chatID, fmt.Sprintf("m%d", i))
		require.NoError(t, err)
	}
	_, err := e.Send(ctx, chatID, "one too many")
	require.ErrorIs(t, err, ErrSendRate)
	require.True(t, strings.HasPrefix(err.Error(), CodeSendRate), "the app tells it by its code: %v", err)
	_, err = e.Reply(ctx, messages(t, e, chatID)[0].ID, "also counted")
	require.ErrorIs(t, err, ErrSendRate)
	_, err = e.SendFile(ctx, chatID, "/nonexistent", "file", "text/plain", "a.txt", store.MediaInfo{})
	require.ErrorIs(t, err, ErrSendRate)
	c.Advance(time.Minute + time.Second)
	_, err = e.Send(ctx, chatID, "later")
	require.NoError(t, err)
}

func TestMarkReadOfAChatAlreadyReadSendsNoReceipt(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	chat := onlyChat(t, e).ID
	net.DeliverReadReceipt("c1", "m1") // read on the phone
	require.Eventually(t, func() bool { return !onlyChat(t, e).Unread }, 5*time.Second, 5*time.Millisecond)
	require.NoError(t, e.MarkRead(ctx, chat))
	require.Empty(t, net.ReadReceipts(), "nothing was unread here")
}

// A chat opened while the engine cannot reach the network is read here, and the network is still told once it can.
func TestMarkReadRefusedWhileHaltedStillSendsItsReceiptLater(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	chat := onlyChat(t, e).ID
	e.haltUntilRestart("test")
	require.ErrorIs(t, e.MarkRead(ctx, chat), ErrStopped)
	require.Empty(t, net.ReadReceipts())
	require.NoError(t, e.Reconnect())
	<-e.Started()
	require.NoError(t, e.MarkRead(ctx, chat))
	require.NoError(t, e.MarkRead(ctx, chat))
	require.Equal(t, []string{"m1"}, net.ReadReceipts(), "the first open could not tell the network: the next one does, once")
}

// A send that cannot happen costs no place in the minute.
func TestRefusedSendsDoNotSpendTheSendValve(t *testing.T) {
	e, net, _, _, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	for range 2 * sendsPerMinute {
		_, err := e.SendFile(ctx, chatID, "/nonexistent", "file", "text/plain", "a.txt", store.MediaInfo{})
		require.Error(t, err)
		require.NotErrorIs(t, err, ErrSendRate)
	}
	_, err := e.Send(ctx, chatID, "fine")
	require.NoError(t, err)
}

// The mark that the network was not told is kept in the store, so a restart does not lose it.
func TestMarkReadOwedAcrossARestartIsTold(t *testing.T) {
	e, net, dir := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	chat := onlyChat(t, e).ID
	e.haltUntilRestart("test")
	require.ErrorIs(t, e.MarkRead(ctx, chat), ErrStopped)
	require.Empty(t, net.ReadReceipts())
	e.Close()

	e = open(t, dir, net, nil)
	require.NoError(t, e.MarkRead(ctx, chat))
	require.Equal(t, []string{"m1"}, net.ReadReceipts(), "the opening before the restart is told now")
	require.NoError(t, e.MarkRead(ctx, chat))
	require.Equal(t, []string{"m1"}, net.ReadReceipts(), "once")
}

// A network that would otherwise add its own line about a view-once message, and
// a timer of minutes, is told that the engine handles them.
func TestOnlyAProfileThatHidesViewOnceAsksForViewLimitedMedia(t *testing.T) {
	require.True(t, bridgeConfig(5, &Profile{HideViewOnce: true}).ViewLimitedMedia)
	require.False(t, bridgeConfig(5, &Profile{}).ViewLimitedMedia)
	require.False(t, bridgeConfig(5, messenger()).ViewLimitedMedia)
}
