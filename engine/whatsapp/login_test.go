package whatsapp_test

import (
	"context"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-whatsapp/pkg/connector"
	"go.mau.fi/whatsmeow"

	"unifiedmessenger/engine/core"
	"unifiedmessenger/engine/fakewa"
	"unifiedmessenger/engine/whatsapp"
)

// clock is the time of the limit on codes, moved by the test.
type clock struct {
	mu sync.Mutex
	t  time.Time
}

func (c *clock) now() time.Time {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.t
}

func (c *clock) advance(d time.Duration) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.t = c.t.Add(d)
}

// linking is an engine with no login yet.
type linking struct {
	e   *core.Engine
	net *fakewa.Network
	dir string
	clk *clock
}

func openLinking(t *testing.T, dir string, net *fakewa.Network, clk *clock, wait time.Duration) *linking {
	t.Helper()
	e, err := core.Open(ctx, core.Config{
		DataDir: dir, Key: make([]byte, 32), Network: net, Profile: whatsapp.Profile("whatsapp1"),
		ConnectWindow: time.Millisecond, PairingWait: wait, Now: clk.now,
	})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	return &linking{e: e, net: net, dir: dir, clk: clk}
}

func newLinking(t *testing.T) *linking {
	t.Helper()
	return openLinking(t, t.TempDir(), fakewa.New(), &clock{t: time.Now()}, 0)
}

// ask starts a login and submits the number: one request for a code.
func (l *linking) ask(t *testing.T, number string) (core.Step, error) {
	t.Helper()
	step, err := l.e.StartLogin(ctx, connector.LoginFlowIDPhone)
	require.NoError(t, err)
	require.Equal(t, "user_input", step.Type)
	return l.e.SubmitInput(ctx, map[string]string{"phone_number": number})
}

func (l *linking) slots(t *testing.T) int {
	t.Helper()
	data, err := os.ReadFile(filepath.Join(l.dir, "pairings"))
	if os.IsNotExist(err) {
		return 0
	}
	require.NoError(t, err)
	return len(strings.Fields(string(data)))
}

func TestPhoneStepThenCode(t *testing.T) {
	l := newLinking(t)
	step, err := l.e.StartLogin(ctx, connector.LoginFlowIDPhone)
	require.NoError(t, err)
	assert.Equal(t, "user_input", step.Type)
	require.Len(t, step.Fields, 1)
	assert.Equal(t, "phone_number", step.Fields[0].ID)

	step, err = l.e.SubmitInput(ctx, map[string]string{"phone_number": "+48123456789"})
	require.NoError(t, err)
	assert.Equal(t, "display_and_wait", step.Type)
	assert.Equal(t, "code", step.Display)
	require.Len(t, l.net.PairingCodes(), 1)
	assert.Equal(t, l.net.PairingCodes()[0], step.DisplayData)
}

func TestWaitCompletesWhenCodeEntered(t *testing.T) {
	l := newLinking(t)
	_, err := l.ask(t, "+48123456789")
	require.NoError(t, err)
	l.net.EnterCode()

	step, err := l.e.WaitLogin(ctx)
	require.NoError(t, err)
	assert.Equal(t, "complete", step.Type)
	in, err := l.e.LoggedIn(ctx)
	require.NoError(t, err)
	assert.True(t, in)
	assert.Equal(t, 1, l.net.Connects())
	// The connect that the network made counts against the limit.
	data, err := os.ReadFile(filepath.Join(l.dir, "connects"))
	require.NoError(t, err)
	assert.Len(t, strings.Fields(string(data)), 1)
	is, _ := l.e.Halted()
	assert.False(t, is)
}

func TestWaitWithoutACodeIsRefused(t *testing.T) {
	l := newLinking(t)
	_, err := l.e.WaitLogin(ctx)
	require.Error(t, err)
	_, err = l.e.StartLogin(ctx, connector.LoginFlowIDPhone)
	require.NoError(t, err)
	_, err = l.e.WaitLogin(ctx)
	require.Error(t, err, "waited at the number step")
}

func TestBadNumbersNeverReachTheNetwork(t *testing.T) {
	l := newLinking(t)
	_, err := l.e.StartLogin(ctx, connector.LoginFlowIDPhone)
	require.NoError(t, err)
	for _, number := range []string{
		"", "12345", "+48 12", "abc", "+0123456789", "48123456789@s.whatsapp.net",
		"+48123456789@s.whatsapp.net", "+1234567890123456", "++48123456789", "+48 123 456 78x",
	} {
		_, err := l.e.SubmitInput(ctx, map[string]string{"phone_number": number})
		require.ErrorIs(t, err, whatsapp.ErrBadNumber, "number %q", number)
		assert.NotContains(t, err.Error(), "s.whatsapp.net")
	}
	assert.Zero(t, l.net.PairingRequests())
	// A mistake spends no slot, and the step is still there to answer.
	assert.Zero(t, l.slots(t))
	step, err := l.e.SubmitInput(ctx, map[string]string{"phone_number": "+48123456789"})
	require.NoError(t, err)
	assert.Equal(t, "display_and_wait", step.Type)
	assert.Equal(t, 1, l.slots(t))
}

func TestNumberWithSpacesIsNormalised(t *testing.T) {
	l := newLinking(t)
	_, err := l.ask(t, "+48 123-456 789")
	require.NoError(t, err)
	assert.Equal(t, []string{"+48123456789"}, l.net.PairingPhones())

	_, err = l.ask(t, "+1 (555) 010-0001")
	require.Error(t, err, "the second ask came too soon")
	l.clk.advance(2 * time.Minute)
	_, err = l.ask(t, "+1 (555) 010-0001")
	require.NoError(t, err)
	assert.Equal(t, []string{"+48123456789", "+15550100001"}, l.net.PairingPhones())
}

func TestFourthCodeRequestInAnHourIsRefused(t *testing.T) {
	l := newLinking(t)
	first := l.clk.now()
	for range 3 {
		_, err := l.ask(t, "+48123456789")
		require.NoError(t, err)
		l.clk.advance(61 * time.Second)
	}
	_, err := l.ask(t, "+48123456789")
	require.ErrorIs(t, err, core.ErrPairingLimit)
	assert.Regexp(t, `after [0-2][0-9]:[0-5][0-9]$`, err.Error())
	assert.Equal(t, 3, l.net.PairingRequests())

	// The window is from the first request.
	l.clk.advance(time.Hour - 3*61*time.Second + time.Second)
	require.Greater(t, l.clk.now().Sub(first), time.Hour)
	_, err = l.ask(t, "+48123456789")
	require.NoError(t, err)
	assert.Equal(t, 4, l.net.PairingRequests())
}

func TestLimitSurvivesRestart(t *testing.T) {
	dir, net, clk := t.TempDir(), fakewa.New(), &clock{t: time.Now()}
	l := openLinking(t, dir, net, clk, 0)
	for range 3 {
		_, err := l.ask(t, "+48123456789")
		require.NoError(t, err)
		clk.advance(61 * time.Second)
	}
	l.e.Close()

	again := openLinking(t, dir, net, clk, 0)
	_, err := again.ask(t, "+48123456789")
	require.ErrorIs(t, err, core.ErrPairingLimit)
	assert.Equal(t, 3, net.PairingRequests())
}

func TestADamagedRecordCountsAsFull(t *testing.T) {
	l := newLinking(t)
	require.NoError(t, os.WriteFile(filepath.Join(l.dir, "pairings"), []byte("garbage"), 0o600))
	_, err := l.ask(t, "+48123456789")
	require.ErrorIs(t, err, core.ErrPairingLimit)
	assert.Zero(t, l.net.PairingRequests())
}

func TestTooSoonIsRefused(t *testing.T) {
	l := newLinking(t)
	_, err := l.ask(t, "+48123456789")
	require.NoError(t, err)
	l.clk.advance(10 * time.Second)
	_, err = l.ask(t, "+48123456789")
	require.ErrorIs(t, err, core.ErrPairingLimit)
	assert.Equal(t, 1, l.net.PairingRequests())

	l.clk.advance(51 * time.Second)
	_, err = l.ask(t, "+48123456789")
	require.NoError(t, err)
	assert.Equal(t, 2, l.net.PairingRequests())
}

func TestExpiredCodeIsNotAHalt(t *testing.T) {
	l := newLinking(t)
	_, err := l.ask(t, "+48123456789")
	require.NoError(t, err)
	l.net.ExpireCode()

	_, err = l.e.WaitLogin(ctx)
	require.ErrorIs(t, err, connector.ErrLoginTimeout)
	is, _ := l.e.Halted()
	assert.False(t, is)
	assert.Positive(t, l.net.LoginCancels())
	in, err := l.e.LoggedIn(ctx)
	require.NoError(t, err)
	assert.False(t, in)

	// The login state is gone, and a new one works after the interval.
	_, err = l.e.WaitLogin(ctx)
	require.Error(t, err)
	l.clk.advance(61 * time.Second)
	step, err := l.ask(t, "+48123456789")
	require.NoError(t, err)
	assert.Equal(t, "display_and_wait", step.Type)
}

func TestWaitTimesOut(t *testing.T) {
	l := openLinking(t, t.TempDir(), fakewa.New(), &clock{t: time.Now()}, 50*time.Millisecond)
	_, err := l.ask(t, "+48123456789")
	require.NoError(t, err)

	start := time.Now()
	_, err = l.e.WaitLogin(ctx)
	require.Error(t, err)
	assert.Less(t, time.Since(start), 5*time.Second)
	assert.Positive(t, l.net.LoginCancels(), "the network was not told")
	is, _ := l.e.Halted()
	assert.False(t, is)
	_, err = l.e.WaitLogin(ctx)
	require.Error(t, err, "the login state is still there")
}

func TestLeavingTheWaitCancelsTheLogin(t *testing.T) {
	l := newLinking(t)
	_, err := l.ask(t, "+48123456789")
	require.NoError(t, err)
	waitCtx, cancel := context.WithCancel(ctx)
	done := make(chan error, 1)
	go func() {
		_, err := l.e.WaitLogin(waitCtx)
		done <- err
	}()
	cancel()
	select {
	case err := <-done:
		require.Error(t, err)
	case <-time.After(5 * time.Second):
		t.Fatal("the wait did not end")
	}
	is, _ := l.e.Halted()
	assert.False(t, is)
	assert.Positive(t, l.net.LoginCancels())
}

func TestRateLimitedPairingHalts(t *testing.T) {
	l := newLinking(t)
	l.net.FailPairing(whatsmeow.ErrIQRateOverLimit)
	_, err := l.ask(t, "+48123456789")
	require.ErrorIs(t, err, core.ErrHalted)
	is, code := l.e.Halted()
	assert.True(t, is)
	assert.Equal(t, "rate-limited", code)
}

func TestDoubleSubmitSpendsOneSlot(t *testing.T) {
	l := newLinking(t)
	_, err := l.e.StartLogin(ctx, connector.LoginFlowIDPhone)
	require.NoError(t, err)
	release := l.net.HoldPairing()
	t.Cleanup(release)

	first := make(chan error, 1)
	go func() {
		_, err := l.e.SubmitInput(ctx, map[string]string{"phone_number": "+48123456789"})
		first <- err
	}()
	require.Eventually(t, func() bool { return l.net.PairingRequests() == 1 }, 5*time.Second, 5*time.Millisecond)

	_, err = l.e.SubmitInput(ctx, map[string]string{"phone_number": "+48123456789"})
	require.ErrorIs(t, err, core.ErrLoginBusy)
	release()
	require.NoError(t, <-first)
	assert.Equal(t, 1, l.net.PairingRequests())
	assert.Equal(t, 1, l.slots(t))
}

func TestLoginMakesNoRequestBeforeSubmit(t *testing.T) {
	l := newLinking(t)
	_, err := l.e.StartLogin(ctx, connector.LoginFlowIDPhone)
	require.NoError(t, err)
	assert.Zero(t, l.net.PairingRequests())
	assert.Zero(t, l.net.Connects())
	assert.Zero(t, l.slots(t))
}
