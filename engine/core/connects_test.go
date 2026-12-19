package core

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"
	"maunium.net/go/mautrix/bridgev2/status"

	"unifiedmessenger/engine/fakenet"
	"unifiedmessenger/engine/localmatrix"
)

// openLimited opens with a connect window and does not wait for the connect.
func openLimited(t *testing.T, dir string, net *fakenet.Network, window time.Duration, s *sink) *Engine {
	t.Helper()
	cfg := Config{DataDir: dir, Key: make([]byte, 32), Network: net, ConnectWindow: window}
	if s != nil {
		cfg.Sink = s.add
	}
	e, err := Open(ctx, cfg)
	require.NoError(t, err)
	t.Cleanup(e.Close)
	return e
}

// withLogin returns a data directory with a login and one chat, and no connect
// counted yet.
func withLogin(t *testing.T) (string, *fakenet.Network) {
	t.Helper()
	dir, net := t.TempDir(), fakenet.New()
	e := openLimited(t, dir, net, time.Hour, nil)
	<-e.Started()
	require.NoError(t, net.AddLogin(ctx))
	net.Deliver("c1", "m1", "bob", "hi")
	e.Close()
	return dir, net
}

// connectTimes opens and closes the engine, connecting each time.
func connectTimes(t *testing.T, dir string, net *fakenet.Network, window time.Duration, times int) {
	t.Helper()
	before := net.Connects()
	for range times {
		e := openLimited(t, dir, net, window, nil)
		<-e.Started()
		e.Close()
	}
	require.Equal(t, before+times, net.Connects())
}

func requireConnectsAfterWaiting(t *testing.T, e *Engine, net *fakenet.Network, connects int) {
	t.Helper()
	require.Eventually(t, func() bool {
		return net.Connects() == connects && e.WaitingUntil() == 0
	}, 10*time.Second, 10*time.Millisecond)
}

// requireWaitsAtMost checks that the engine waits, and no longer than window.
func requireWaitsAtMost(t *testing.T, e *Engine, window time.Duration) {
	t.Helper()
	until := e.WaitingUntil()
	require.Positive(t, until)
	require.LessOrEqual(t, until, time.Now().Add(window).UnixMilli())
}

func TestTheFourthConnectInAWindowWaits(t *testing.T) {
	const window = 3 * time.Second
	dir, net := withLogin(t)
	connectTimes(t, dir, net, window, 3)

	s := &sink{}
	e := openLimited(t, dir, net, window, s)
	requireWaitsAtMost(t, e, window)
	require.Equal(t, 3, net.Connects())
	require.True(t, s.has(localmatrix.Event{Type: "state", Status: "waiting"}))
	_, err := e.Send(ctx, onlyChat(t, e).ID, "yo")
	require.ErrorIs(t, err, ErrStarting)
	requireConnectsAfterWaiting(t, e, net, 4)
}

func TestClosingWhileWaitingConnectsNothing(t *testing.T) {
	dir, net := withLogin(t)
	connectTimes(t, dir, net, time.Hour, 3)
	e := openLimited(t, dir, net, time.Hour, nil)
	require.Positive(t, e.WaitingUntil())
	requireCloses(t, e)
	require.Equal(t, 3, net.Connects())
}

func TestAHaltWhileWaitingConnectsNothing(t *testing.T) {
	dir, net := withLogin(t)
	connectTimes(t, dir, net, time.Hour, 3)
	e := openLimited(t, dir, net, time.Hour, nil)
	e.br.Log.Error().Err(httpclient.ErrCheckpointRequired).Msg("Failed to load")
	select {
	case <-e.Started():
	case <-time.After(5 * time.Second):
		t.Fatal("still waiting to connect")
	}
	require.Zero(t, e.WaitingUntil())
	require.Equal(t, 3, net.Connects())
}

func TestOpensWithoutALoginAreNotCounted(t *testing.T) {
	dir, net := t.TempDir(), fakenet.New()
	for range 5 {
		e := openLimited(t, dir, net, time.Hour, nil)
		require.Zero(t, e.WaitingUntil())
		<-e.Started()
		e.Close()
	}
}

func TestADamagedCountWaits(t *testing.T) {
	const window = time.Second
	dir, net := withLogin(t)
	require.NoError(t, os.WriteFile(filepath.Join(dir, "connects"), []byte("garbage"), 0o600))
	e := openLimited(t, dir, net, window, nil)
	requireWaitsAtMost(t, e, window)
	require.Zero(t, net.Connects())
	requireConnectsAfterWaiting(t, e, net, 1)
}

func TestAFutureTimeWaitsAtMostOneWindow(t *testing.T) {
	const window = time.Second
	dir, net := withLogin(t)
	ahead := fmt.Sprintf("%d\n", time.Now().Add(24*time.Hour).UnixMilli())
	require.NoError(t, os.WriteFile(filepath.Join(dir, "connects"), []byte(strings.Repeat(ahead, 3)), 0o600))
	e := openLimited(t, dir, net, window, nil)
	requireWaitsAtMost(t, e, window)
	requireConnectsAfterWaiting(t, e, net, 1)
}

// stopForTransport stops the engine as being offline does.
func stopForTransport(t *testing.T, e *Engine, net *fakenet.Network) {
	t.Helper()
	net.SetState(metaConnectError(httpclient.ErrRequestFailed.Error()))
	requireHalts(t, e)
}

func TestReconnectAfterATransportStop(t *testing.T) {
	e, net, _ := loggedIn(t)
	stopForTransport(t, e, net)
	require.True(t, e.Reconnectable())
	connects := net.Connects()
	require.NoError(t, e.Reconnect())
	<-e.Started()
	require.Equal(t, connects+1, net.Connects())
	require.False(t, halted(e))
	require.False(t, e.Reconnectable())
}

func TestReconnectIsCounted(t *testing.T) {
	dir, net := withLogin(t)
	connectTimes(t, dir, net, time.Hour, 2)
	e := openLimited(t, dir, net, time.Hour, nil)
	<-e.Started()
	stopForTransport(t, e, net)
	require.NoError(t, e.Reconnect())
	require.Positive(t, e.WaitingUntil())
	require.Equal(t, 3, net.Connects())
}

func TestNoReconnectAfterAnAccountWarning(t *testing.T) {
	e, net, dir := loggedIn(t)
	net.SetState(status.BridgeState{StateEvent: status.StateBadCredentials, Error: "fb-checkpoint"})
	requireHalts(t, e)
	connects := net.Connects()
	require.False(t, e.Reconnectable())
	require.ErrorIs(t, e.Reconnect(), ErrHalted)
	require.Equal(t, connects, net.Connects())
	requireStaysHalted(t, e, net, dir, "fb-checkpoint")
}

// A warning can arrive while a restart is on its way.
func TestAHaltedEngineNeverStarts(t *testing.T) {
	e, net, _ := loggedIn(t)
	stopForTransport(t, e, net)
	connects := net.Connects()
	require.ErrorIs(t, e.start(), ErrHalted)
	require.Equal(t, connects, net.Connects())
}

func TestTwoReconnectTapsConnectOnce(t *testing.T) {
	e, net, _ := loggedIn(t)
	stopForTransport(t, e, net)
	connects := net.Connects()
	var taps sync.WaitGroup
	for range 2 {
		taps.Go(func() {
			if err := e.Reconnect(); err != nil {
				t.Error(err)
			}
		})
	}
	taps.Wait()
	<-e.Started()
	require.Equal(t, connects+1, net.Connects())
}

// Calling it an account warning would make the owner think Facebook flagged them.
func TestAReplyAfterATransportStopDoesNotBlameTheAccount(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	chatID := onlyChat(t, e).ID
	stopForTransport(t, e, net)
	_, err := e.Send(ctx, chatID, "yo")
	require.EqualError(t, err, "stopped, tap Reconnect")
}

// The app must not look as if it runs while nothing is connected.
func TestAFailedRestartStaysStopped(t *testing.T) {
	e, net, _ := loggedIn(t)
	stopForTransport(t, e, net)
	net.FailStart(errors.New("disk full"))
	require.Error(t, e.Reconnect())
	require.True(t, halted(e))
	require.True(t, e.Reconnectable())
	net.FailStart(nil)
	require.NoError(t, e.Reconnect())
	<-e.Started()
	require.False(t, halted(e))
}

// Go timers stand still while Android sleeps.
func TestAWaitEndsOnceTheWallClockHasPassedIt(t *testing.T) {
	start := time.Now().Round(0)
	calls := 0
	clock := func() time.Time {
		if calls++; calls > 1 {
			return start.Add(2 * time.Hour) // the phone slept
		}
		return start
	}
	done := make(chan bool, 1)
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	go func() { done <- sleepUntil(ctx, start.Add(time.Hour), clock, time.Millisecond) }()
	select {
	case waited := <-done:
		require.True(t, waited)
	case <-time.After(time.Second):
		t.Fatal("still waiting")
	}
}

// A clock set back must not stretch the wait.
func TestAWaitIsNoLongerThanItWasWhenItStarted(t *testing.T) {
	start := time.Now().Round(0)
	calls := 0
	clock := func() time.Time {
		if calls++; calls > 1 {
			return start.Add(-24 * time.Hour)
		}
		return start
	}
	done := make(chan bool, 1)
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	go func() { done <- sleepUntil(ctx, start.Add(50*time.Millisecond), clock, time.Millisecond) }()
	select {
	case waited := <-done:
		require.True(t, waited)
	case <-time.After(time.Second):
		t.Fatal("still waiting")
	}
}

func TestSlotsKeepTheirOwnFilesLimitsAndGaps(t *testing.T) {
	dir, now := t.TempDir(), time.Now()
	// Three in an hour, at least a minute apart.
	for i := range 3 {
		retry, err := reserveSlot(dir, "slots", time.Hour, 3, time.Minute, now.Add(time.Duration(i)*61*time.Second))
		require.NoError(t, err)
		require.True(t, retry.IsZero(), "slot %d", i)
	}
	third := now.Add(2 * 61 * time.Second)
	// Full: when the first leaves the window.
	retry, err := reserveSlot(dir, "slots", time.Hour, 3, time.Minute, third.Add(61*time.Second))
	require.NoError(t, err)
	require.WithinDuration(t, now.Add(time.Hour), retry, time.Millisecond)

	// Another file is another count, and one too soon says when the gap ends.
	retry, err = reserveSlot(dir, "other", time.Hour, 3, time.Minute, now)
	require.NoError(t, err)
	require.True(t, retry.IsZero())
	retry, err = reserveSlot(dir, "other", time.Hour, 3, time.Minute, now.Add(10*time.Second))
	require.NoError(t, err)
	require.WithinDuration(t, now.Add(time.Minute), retry, time.Millisecond)
	// Refused records nothing: the gap is from the one that was accepted.
	retry, err = reserveSlot(dir, "other", time.Hour, 3, time.Minute, now.Add(61*time.Second))
	require.NoError(t, err)
	require.True(t, retry.IsZero())
}

func TestWithoutAGapSlotsMayFollowEachOther(t *testing.T) {
	dir, now := t.TempDir(), time.Now()
	for range 3 {
		retry, err := reserveSlot(dir, "slots", time.Hour, 3, 0, now)
		require.NoError(t, err)
		require.True(t, retry.IsZero())
	}
	retry, err := reserveSlot(dir, "slots", time.Hour, 3, 0, now)
	require.NoError(t, err)
	require.False(t, retry.IsZero())
}

// WaitLogin and Resume can reserve at once: the limit holds.
func TestConcurrentReservationsNeverExceedTheLimit(t *testing.T) {
	dir, now := t.TempDir(), time.Now()
	var wg sync.WaitGroup
	var mu sync.Mutex
	granted := 0
	for range 40 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			retry, err := reserveSlot(dir, "slots", time.Hour, 3, 0, now)
			require.NoError(t, err)
			if retry.IsZero() {
				mu.Lock()
				granted++
				mu.Unlock()
			}
		}()
	}
	wg.Wait()
	require.Equal(t, 3, granted)
}

// A connect the network made itself happened: it counts even when the window was full.
func TestARecordedConnectCountsWhenTheWindowWasFull(t *testing.T) {
	dir, t0 := t.TempDir(), time.Now()
	for range connectLimit {
		retry, err := reserveConnect(dir, time.Hour, t0)
		require.NoError(t, err)
		require.True(t, retry.IsZero())
	}
	require.NoError(t, recordConnect(dir, time.Hour, t0.Add(30*time.Minute)))
	// The first three age out at t0+1h; the recorded one is still in the window.
	retry, err := reserveConnect(dir, time.Hour, t0.Add(time.Hour))
	require.NoError(t, err)
	require.True(t, retry.IsZero(), "one in the window, two free")
	retry, err = reserveConnect(dir, time.Hour, t0.Add(time.Hour))
	require.NoError(t, err)
	require.True(t, retry.IsZero())
	retry, err = reserveConnect(dir, time.Hour, t0.Add(time.Hour))
	require.NoError(t, err)
	require.False(t, retry.IsZero(), "the recorded connect still takes a place")
	require.WithinDuration(t, t0.Add(90*time.Minute), retry, time.Second)
}

// A record is replaced whole: a write that fails on the way leaves the old one, never an empty file.
func TestWriteDurablyReplacesWholeOrNotAtAll(t *testing.T) {
	dir := t.TempDir()
	require.NoError(t, writeDurably(dir, "rec", []byte("old")))
	require.NoError(t, os.Mkdir(filepath.Join(dir, "rec"+recordTemp), 0o700)) // the temporary file cannot be made
	require.Error(t, writeDurably(dir, "rec", []byte("new")))
	got, err := os.ReadFile(filepath.Join(dir, "rec"))
	require.NoError(t, err)
	require.Equal(t, "old", string(got))
	require.NoError(t, os.Remove(filepath.Join(dir, "rec"+recordTemp)))
	require.NoError(t, writeDurably(dir, "rec", []byte("new")))
	got, err = os.ReadFile(filepath.Join(dir, "rec"))
	require.NoError(t, err)
	require.Equal(t, "new", string(got))
	require.NoFileExists(t, filepath.Join(dir, "rec"+recordTemp))
}
