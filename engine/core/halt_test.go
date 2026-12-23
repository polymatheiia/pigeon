package core

import (
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/rs/zerolog"
	zlog "github.com/rs/zerolog/log"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/connector"
	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"
	"go.mau.fi/whatsmeow"
	"maunium.net/go/mautrix/bridgev2/status"

	"pigeon/engine/fakenet"
	"pigeon/engine/localmatrix"
)

func halted(e *Engine) bool {
	is, _ := e.Halted()
	return is
}

// requireStaysHalted reopens the engine and checks that it stayed stopped.
func requireStaysHalted(t *testing.T, e *Engine, net *fakenet.Network, dir, code string) *Engine {
	t.Helper()
	e.Close()
	connects := net.Connects()
	e = open(t, dir, net, nil)
	is, got := e.Halted()
	require.True(t, is)
	require.Equal(t, code, got)
	require.Equal(t, connects, net.Connects(), "a halted engine connected")
	return e
}

func requireRefusesEverything(t *testing.T, e *Engine, chatID string) {
	t.Helper()
	_, err := e.Send(ctx, chatID, "yo")
	require.ErrorIs(t, err, ErrHalted)
	require.ErrorIs(t, e.MarkRead(ctx, chatID), ErrHalted)
	_, err = e.LoadOlder(ctx, chatID)
	require.ErrorIs(t, err, ErrHalted)
}

func TestReopenConnectsWhenNotHalted(t *testing.T) {
	e, net, dir := loggedIn(t)
	e.Close()
	connects := net.Connects()
	open(t, dir, net, nil)
	require.Equal(t, connects+1, net.Connects())
}

func TestBadStateHalts(t *testing.T) {
	for _, state := range []status.BridgeStateEvent{status.StateBadCredentials, status.StateUnknownError} {
		t.Run(string(state), func(t *testing.T) {
			dir, net, s := t.TempDir(), fakenet.New(), &sink{}
			e := open(t, dir, net, s)
			require.NoError(t, net.AddLogin(ctx))
			net.Deliver("c1", "m1", "bob", "hi")
			chatID := onlyChat(t, e).ID
			net.SetState(status.BridgeState{StateEvent: state, Error: "fb-checkpoint"})
			require.Eventually(t, func() bool {
				return s.has(localmatrix.Event{Type: "state", Status: "halted", Detail: "fb-checkpoint"})
			}, 5*time.Second, 10*time.Millisecond)
			requireRefusesEverything(t, e, chatID)
			e = requireStaysHalted(t, e, net, dir, "fb-checkpoint")
			requireRefusesEverything(t, e, chatID)
			require.Empty(t, net.Sent())
		})
	}
}

func TestSendWarningHalts(t *testing.T) {
	for code, sendErr := range map[string]error{
		"checkpoint":   httpclient.ErrCheckpointRequired,
		"challenge":    httpclient.ErrChallengeRequired,
		"consent":      httpclient.ErrConsentRequired,
		"suspended":    httpclient.ErrAccountSuspended,
		"logged-out":   httpclient.ErrTokenInvalidated,
		"rate-limited": httpclient.ErrRateLimited,
		"wa-limited":   whatsmeow.ErrIQRateOverLimit,
		// A refusal of a message can be the only sign of a restriction.
		"send-rejected": fmt.Errorf("%w: blocked", connector.ErrServerRejectedMessage),
		"wa-rejected":   fmt.Errorf("%w %d", whatsmeow.ErrServerReturnedError, 463),
	} {
		t.Run(code, func(t *testing.T) {
			e, net, dir := loggedIn(t)
			net.FailSendsWith(fmt.Errorf("meta says: %w", sendErr))
			m := sendTo(t, e, net, "yo")
			require.Equal(t, "failed", m.Status)
			want := code
			switch code {
			case "wa-limited":
				want = "rate-limited"
			case "wa-rejected":
				want = "send-rejected"
			}
			is, got := e.Halted()
			require.True(t, is)
			require.Equal(t, want, got)
			requireStaysHalted(t, e, net, dir, want)
		})
	}
}

// A network logs the warning before it answers, and the log alone halts.
func TestWarningInTheLogKeepsTheAnswerOfTheSend(t *testing.T) {
	e, net, dir := loggedIn(t)
	net.FailSendsWith(httpclient.ErrCheckpointRequired)
	net.AnswerSlowly(200 * time.Millisecond)
	require.Equal(t, "failed", sendTo(t, e, net, "yo").Status)
	requireStaysHalted(t, e, net, dir, "checkpoint")
}

// Nothing answers for a send once the bridge has stopped, and it may have arrived.
func TestSendWithoutAnswerIsUnknownAfterHalt(t *testing.T) {
	dir, net, s := t.TempDir(), fakenet.New(), &sink{}
	e := open(t, dir, net, s)
	require.NoError(t, net.AddLogin(ctx))
	net.Deliver("c1", "m1", "bob", "hi")
	chatID := onlyChat(t, e).ID
	release := net.HoldSends()
	sent := make(chan struct{})
	go func() {
		defer close(sent)
		_, _ = e.Send(ctx, chatID, "yo")
	}()
	defer func() { release(); <-sent }()
	require.Eventually(t, func() bool { return net.Attempts() == 1 }, 5*time.Second, 10*time.Millisecond)
	net.SetState(status.BridgeState{StateEvent: status.StateBadCredentials, Error: "fb-checkpoint"})
	require.Eventually(t, func() bool { return messages(t, e, chatID)[1].Status == "unknown" }, 5*time.Second, 10*time.Millisecond)
	m := messages(t, e, chatID)[1]
	require.Eventually(t, func() bool {
		return s.has(localmatrix.Event{Type: "send_status", ChatID: chatID, MessageID: m.ID, Status: "unknown"})
	}, 5*time.Second, 10*time.Millisecond)
}

func TestHistoryWarningHalts(t *testing.T) {
	e, net, chats := withChats(t, "c1")
	net.FailFetches(httpclient.ErrCheckpointRequired)
	_, err := e.LoadOlder(ctx, chats["c1"])
	require.ErrorIs(t, err, httpclient.ErrCheckpointRequired)
	is, code := e.Halted()
	require.True(t, is)
	require.Equal(t, "checkpoint", code)
	_, err = e.LoadOlder(ctx, chats["c1"])
	require.ErrorIs(t, err, ErrHalted)
	require.Equal(t, 1, net.FetchCount("c1"))
}

func TestQueuedHistoryRequestDoesNotRunAfterHalt(t *testing.T) {
	e, net, chats := withChats(t, "c1", "c2")
	net.FailFetches(httpclient.ErrRateLimited)
	errs := make(chan error, 2)
	for _, chatID := range chats {
		go func() {
			_, err := e.LoadOlder(ctx, chatID)
			errs <- err
		}()
	}
	require.Error(t, <-errs)
	require.Error(t, <-errs)
	require.Equal(t, 1, net.FetchCount("c1")+net.FetchCount("c2"))
}

func TestStoredChatsStayReadableWhenHalted(t *testing.T) {
	e, net, dir := loggedIn(t)
	net.FailSendsWith(httpclient.ErrCheckpointRequired)
	chatID := sendTo(t, e, net, "yo").ChatID
	e = requireStaysHalted(t, e, net, dir, "checkpoint")
	require.Equal(t, chatID, onlyChat(t, e).ID)
	require.Len(t, messages(t, e, chatID), 2)
}

func TestOrdinaryTroubleDoesNotHalt(t *testing.T) {
	dir, net, s := t.TempDir(), fakenet.New(), &sink{}
	e := open(t, dir, net, s)
	require.NoError(t, net.AddLogin(ctx))
	net.FailSendsWith(errors.New("fake send failure"))
	sendTo(t, e, net, "yo")
	net.SetState(status.BridgeState{StateEvent: status.StateTransientDisconnect, Error: "fake-gone"})
	require.Eventually(t, func() bool {
		return s.has(localmatrix.Event{Type: "state", Status: "TRANSIENT_DISCONNECT", Detail: "fake-gone"})
	}, 5*time.Second, 10*time.Millisecond)
	require.False(t, halted(e))
}

func TestResumeNeedsConfirmation(t *testing.T) {
	e, net, dir := loggedIn(t)
	net.FailSendsWith(httpclient.ErrCheckpointRequired)
	chatID := sendTo(t, e, net, "yo").ChatID
	require.Error(t, e.Resume("yes"))
	require.True(t, halted(e))

	net.FailSendsWith(nil)
	connects := net.Connects()
	require.NoError(t, e.Resume("I checked the account"))
	<-e.Started()
	require.False(t, halted(e))
	require.Equal(t, connects+1, net.Connects())
	_, err := e.Send(ctx, chatID, "again")
	require.NoError(t, err)
	require.Equal(t, []string{"again"}, net.Sent())
	e.Close()
	require.False(t, halted(open(t, dir, net, nil)))
}

// A state can arrive while the bridge is still starting.
func TestHaltDuringStartStaysStopped(t *testing.T) {
	e, net, dir := loggedIn(t)
	e.Close()
	net.SetStateOnConnect(status.BridgeState{StateEvent: status.StateBadCredentials, Error: "fb-checkpoint"})
	e = open(t, dir, net, nil)
	require.Eventually(t, func() bool { return halted(e) }, 5*time.Second, 10*time.Millisecond)
	requireStaysHalted(t, e, net, dir, "fb-checkpoint")
}

// mautrix-meta retries or only logs some account errors, such as a rate limit
// while connecting. The log line is then the only sign.
func TestLoggedWarningHalts(t *testing.T) {
	e, net, dir := loggedIn(t)
	e.br.Log.Error().Err(errors.New("some other failure")).Msg("checkpoint required")
	require.False(t, halted(e), "only the error field counts")
	e.br.Log.Error().Err(fmt.Errorf("load page: %w", httpclient.ErrRateLimited)).Msg("Failed to load messages page")
	require.True(t, halted(e))
	requireStaysHalted(t, e, net, dir, "rate-limited")
}

func metaConnectError(goError string) status.BridgeState {
	state := status.BridgeState{StateEvent: status.StateUnknownError, Error: "meta-connect-error"}
	if goError != "" {
		state.Info = map[string]any{"go_error": goError}
	}
	return state
}

func requireHalts(t *testing.T, e *Engine) {
	t.Helper()
	require.Eventually(t, func() bool { return halted(e) }, 5*time.Second, 10*time.Millisecond)
}

// Being offline says nothing about the account: the halt lasts until a restart.
func TestTransportFailureHaltsUntilRestart(t *testing.T) {
	for name, goError := range map[string]string{
		"no detail":    "",
		"request":      "failed to send request: dial tcp: network is unreachable",
		"response":     "failed to read response body: unexpected EOF",
		"server error": "server returned unexpected HTTP status 503",
		"cancelled":    "failed to load inbox: context canceled",
	} {
		t.Run(name, func(t *testing.T) {
			e, net, dir := loggedIn(t)
			net.Deliver("c1", "m1", "bob", "hi")
			chatID := onlyChat(t, e).ID
			net.SetState(metaConnectError(goError))
			requireHalts(t, e)
			requireRefusesEverything(t, e, chatID)
			e.Close()
			connects := net.Connects()
			e = open(t, dir, net, nil)
			require.False(t, halted(e))
			require.Equal(t, connects+1, net.Connects())
		})
	}
}

func TestOtherConnectErrorStaysHalted(t *testing.T) {
	e, net, dir := loggedIn(t)
	net.SetState(metaConnectError("version ID not found"))
	requireHalts(t, e)
	requireStaysHalted(t, e, net, dir, "meta-connect-error")
}

func TestAccountWarningAfterTransportFailureIsRecorded(t *testing.T) {
	e, net, dir := loggedIn(t)
	net.SetState(metaConnectError("failed to send request: timeout"))
	requireHalts(t, e)
	e.br.Log.Error().Err(httpclient.ErrCheckpointRequired).Msg("Failed to load")
	_, code := e.Halted()
	require.Equal(t, "checkpoint", code)
	requireStaysHalted(t, e, net, dir, "checkpoint")
}

// mautrix-meta shows the encrypted side's warnings on a state that otherwise
// says all is well.
func TestEncryptedSideWarningHalts(t *testing.T) {
	for _, code := range []status.BridgeStateErrorCode{connector.WAPermanentError, connector.WACATError} {
		t.Run(string(code), func(t *testing.T) {
			e, net, dir := loggedIn(t)
			net.SetState(status.BridgeState{StateEvent: status.StateConnected, Error: code})
			requireHalts(t, e)
			requireStaysHalted(t, e, net, dir, string(code))
		})
	}
}

// Every event tells which account it is from, when the network has a source.
func TestEventsCarryTheProfileSource(t *testing.T) {
	for source, profile := range map[string]*Profile{"whatsapp1": {Source: "whatsapp1"}, "": nil} {
		t.Run("source "+source, func(t *testing.T) {
			net, s := fakenet.New(), &sink{}
			e, err := Open(ctx, Config{DataDir: t.TempDir(), Key: make([]byte, 32), Network: net, Sink: s.add, ConnectWindow: time.Millisecond, Profile: profile})
			require.NoError(t, err)
			t.Cleanup(e.Close)
			<-e.Started()
			require.NoError(t, net.AddLogin(ctx))
			net.Deliver("c1", "m1", "bob", "hi")
			net.SetState(status.BridgeState{StateEvent: status.StateBadCredentials, Error: "fb-checkpoint"})
			require.Eventually(t, func() bool {
				return s.has(localmatrix.Event{Type: "state", Status: "halted", Detail: "fb-checkpoint", Network: source})
			}, 5*time.Second, 10*time.Millisecond)

			s.mu.Lock()
			defer s.mu.Unlock()
			types := map[string]bool{}
			for _, evt := range s.events {
				require.Equal(t, source, evt.Network, "%+v", evt)
				types[evt.Type] = true
			}
			// The chat and message events were tagged too, not only the state.
			require.True(t, types["chat"] || types["message"], "no chat or message event came: %v", types)
			require.True(t, types["state"])
		})
	}
}

// probe is a logger that tells what was written to it.
type probe struct {
	mu   sync.Mutex
	text strings.Builder
}

func (p *probe) Write(b []byte) (int, error) {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.text.Write(b)
}

func (p *probe) String() string {
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.text.String()
}

// Engines of several accounts share the process, and so its logger.
func TestSharedProcessLeavesTheGlobalLogger(t *testing.T) {
	// Compared by what it does: reflecting over a logger reads its file's state,
	// which other goroutines change.
	install := func() (*probe, *zerolog.Logger) {
		p := &probe{}
		logger := zerolog.New(p)
		zlog.Logger, zerolog.DefaultContextLogger = logger, &logger
		return p, &logger
	}
	saved, savedDefault := zlog.Logger, zerolog.DefaultContextLogger
	t.Cleanup(func() { zlog.Logger, zerolog.DefaultContextLogger = saved, savedDefault })

	// Without the flag the engine takes the logger over, as Messenger's does.
	// Closed at once: nothing else may be using the logger while it changes.
	taken, _ := install()
	open(t, t.TempDir(), fakenet.New(), nil).Close()
	zlog.Logger.Info().Msg("probe")
	require.NotContains(t, taken.String(), "probe", "the unshared engine left the logger as it was: the check below shows nothing")

	kept, keptDefault := install()
	e, err := Open(ctx, Config{DataDir: t.TempDir(), Key: make([]byte, 32), Network: fakenet.New(), Profile: &Profile{SharedProcess: true}})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	zlog.Logger.Info().Msg("probe")
	require.Contains(t, kept.String(), "probe")
	require.Same(t, keptDefault, zerolog.DefaultContextLogger)
}

// A profile without rules of its own halts as Messenger does.
func TestProfileWithoutRulesKeepsMessengersRules(t *testing.T) {
	dir, net, s := t.TempDir(), fakenet.New(), &sink{}
	e, err := Open(ctx, Config{DataDir: dir, Key: make([]byte, 32), Network: net, Sink: s.add, ConnectWindow: time.Millisecond, Profile: &Profile{Source: "x"}})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	require.NoError(t, net.AddLogin(ctx))
	net.SetState(status.BridgeState{StateEvent: status.StateBadCredentials, Error: "fb-checkpoint"})
	require.Eventually(t, func() bool { return halted(e) }, 5*time.Second, 10*time.Millisecond)
}

// A halt that could not be written is written again when the disk allows, so a restart stays stopped.
func TestHaltThatCouldNotBeWrittenIsWrittenLater(t *testing.T) {
	dir, net, c, s := t.TempDir(), fakenet.New(), newClock(), &sink{}
	e := openClock(t, dir, net, c, s)
	require.NoError(t, net.AddLogin(ctx))
	net.Deliver("c1", "m1", "bob", "hi")
	chatID := onlyChat(t, e).ID
	require.NoError(t, os.Mkdir(filepath.Join(dir, haltFile), 0o700)) // the record cannot be written
	net.SetState(status.BridgeState{StateEvent: status.StateBadCredentials, Error: "fb-checkpoint"})
	require.Eventually(t, func() bool {
		return s.has(localmatrix.Event{Type: "state", Status: "halted", Detail: "fb-checkpoint"})
	}, 5*time.Second, 10*time.Millisecond)
	requireRefusesEverything(t, e, chatID)
	require.False(t, e.Reconnectable(), "an account warning is not lifted by Reconnect")
	require.NoError(t, os.Remove(filepath.Join(dir, haltFile)))
	// Not tried on every call: each try is two fsyncs under the engine's lock.
	_, err := e.Send(ctx, chatID, "yo")
	require.ErrorIs(t, err, ErrHalted)
	require.NoFileExists(t, filepath.Join(dir, haltFile), "tried again too soon")
	c.Advance(haltWriteRetry)
	_, err = e.Send(ctx, chatID, "yo") // the next use after the wait writes the record
	require.ErrorIs(t, err, ErrHalted)
	require.FileExists(t, filepath.Join(dir, haltFile))
	e = requireStaysHalted(t, e, net, dir, "fb-checkpoint")
	require.Empty(t, net.Sent())
}

// A restart that fails to lift the halt leaves the engine as it was, down to the connector it answers through.
func TestFailedResumeKeepsTheCurrentConnector(t *testing.T) {
	e, net, dir := loggedIn(t)
	net.FailSendsWith(httpclient.ErrCheckpointRequired)
	sendTo(t, e, net, "yo")
	require.True(t, halted(e))
	before := e.matrix()
	require.NoError(t, os.Remove(filepath.Join(dir, haltFile)))
	require.NoError(t, os.MkdirAll(filepath.Join(dir, haltFile, "x"), 0o700)) // the record cannot be removed
	require.Error(t, e.Resume(resumeConfirmation))
	require.Same(t, before, e.matrix())
}
