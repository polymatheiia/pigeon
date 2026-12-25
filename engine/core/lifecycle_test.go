package core

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"
	"maunium.net/go/mautrix/bridgev2"

	"pigeon/engine/fakenet"
	"pigeon/engine/localmatrix"
)

// How a stopped bridge is replaced differs between Resume, logging in again,
// RetryHistory and LogOut in what each does when it goes wrong. These tests pin
// that down.

// breakable is a network whose next bridge can be made to fail to start, or to
// meet a warning while it is built.
type breakable struct {
	*handingOver
	startErr error
	building func()
}

func (n *breakable) Init(br *bridgev2.Bridge) {
	n.handingOver.Init(br)
	if n.building != nil {
		n.building()
	}
}

func (n *breakable) Start(ctx context.Context) error {
	if n.startErr != nil {
		return n.startErr
	}
	return n.handingOver.Start(ctx)
}

func openBreakable(t *testing.T) (*Engine, *breakable, string, *sink) {
	t.Helper()
	dir, s := t.TempDir(), &sink{}
	net := &breakable{handingOver: &handingOver{Network: fakenet.New()}}
	e, err := Open(ctx, Config{DataDir: dir, Key: make([]byte, 32), Network: net, ConnectWindow: 1, HistoryDelaySeconds: 1, Sink: s.add})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	require.NoError(t, net.AddLogin(ctx))
	return e, net, dir, s
}

// breakBuild makes the removal of a log out's files fail, so that no bridge can
// be built while the log out is noted. The returned function repairs it.
func breakBuild(t *testing.T, dir string) func() {
	t.Helper()
	locked := filepath.Join(dir, "backup-tmp", "locked")
	require.NoError(t, os.MkdirAll(locked, 0o700))
	require.NoError(t, os.WriteFile(filepath.Join(locked, "file"), nil, 0o600))
	require.NoError(t, os.Chmod(locked, 0o500))
	repair := func() { _ = os.Chmod(locked, 0o700) }
	t.Cleanup(repair)
	return repair
}

func noteLogOut(t *testing.T, dir string) {
	t.Helper()
	require.NoError(t, os.WriteFile(filepath.Join(dir, leavingFile), nil, 0o600))
}

func haltedWith(t *testing.T, e *Engine, code string, reconnectable bool) {
	t.Helper()
	halted, got := e.Halted()
	require.True(t, halted)
	require.Equal(t, code, got)
	require.Equal(t, reconnectable, e.Reconnectable())
}

var errNoStart = errors.New("no start")

func startFailedEvent() localmatrix.Event {
	return localmatrix.Event{Type: "state", Status: "halted", Detail: "start-failed"}
}

func TestResumeThatCannotBuildKeepsTheHalt(t *testing.T) {
	e, _, dir, s := openBreakable(t)
	e.halt("checkpoint")
	breakBuild(t, dir)
	noteLogOut(t, dir)
	require.ErrorContains(t, e.Resume(resumeConfirmation), "finish the log out")
	haltedWith(t, e, "checkpoint", false)
	require.False(t, s.has(startFailedEvent()))
}

func TestReconnectThatCannotBuildKeepsTheHalt(t *testing.T) {
	e, _, dir, s := openBreakable(t)
	e.haltUntilRestart("offline")
	breakBuild(t, dir)
	noteLogOut(t, dir)
	require.ErrorContains(t, e.Reconnect(), "finish the log out")
	haltedWith(t, e, "offline", true)
	require.False(t, s.has(startFailedEvent()))
}

func TestResumeThatCannotStartStopsUntilRestart(t *testing.T) {
	e, net, _, _ := openBreakable(t)
	e.halt("checkpoint")
	net.startErr = errNoStart
	require.ErrorIs(t, e.Resume(resumeConfirmation), errNoStart)
	haltedWith(t, e, "start-failed", true)
}

func TestAWarningWhileReconnectingStays(t *testing.T) {
	e, net, _, _ := openBreakable(t)
	e.haltUntilRestart("offline")
	net.building = func() { e.halt("checkpoint") }
	require.ErrorIs(t, e.Reconnect(), ErrHalted)
	haltedWith(t, e, "checkpoint", false)
}

func TestLogInAgainThatCannotBuildKeepsTheHalt(t *testing.T) {
	e, _, dir, s := openBreakable(t)
	e.halt("logged-out")
	breakBuild(t, dir)
	noteLogOut(t, dir)
	require.ErrorContains(t, e.openForLogin(), "finish the log out")
	require.False(t, e.loggingInAgain())
	require.False(t, s.has(startFailedEvent()))
}

func TestLogInAgainThatCannotStartGoesBackToTheHalt(t *testing.T) {
	e, net, dir, s := openBreakable(t)
	e.halt("logged-out")
	net.startErr = errNoStart
	require.ErrorIs(t, e.openForLogin(), errNoStart)
	require.False(t, e.loggingInAgain())
	haltedWith(t, e, "logged-out", false)
	code, err := readHalt(dir)
	require.NoError(t, err)
	require.Equal(t, "logged-out", code)
	require.False(t, s.has(startFailedEvent()))
}

func TestRetryHistoryThatCannotBuildStopsUntilRestart(t *testing.T) {
	e, net, dir, _ := openBreakable(t)
	net.report(HistoryFailed)
	breakBuild(t, dir)
	noteLogOut(t, dir)
	require.ErrorContains(t, e.RetryHistory(), "finish the log out")
	haltedWith(t, e, "start-failed", true)
}

func TestRetryHistoryThatCannotStartStopsUntilRestart(t *testing.T) {
	e, net, _, _ := openBreakable(t)
	net.report(HistoryFailed)
	net.startErr = errNoStart
	require.ErrorIs(t, e.RetryHistory(), errNoStart)
	haltedWith(t, e, "start-failed", true)
}

func TestAWarningWhileRetryingHistoryStays(t *testing.T) {
	e, net, _, s := openBreakable(t)
	net.report(HistoryFailed)
	net.building = func() { e.halt("checkpoint") }
	require.ErrorIs(t, e.RetryHistory(), ErrHalted)
	haltedWith(t, e, "checkpoint", false)
	require.False(t, s.has(startFailedEvent()))
}

func TestLogOutThatCannotBuildStopsAndIsFinishedByReconnect(t *testing.T) {
	e, _, dir, s := openBreakable(t)
	repair := breakBuild(t, dir)
	_, err := e.LogOut(ctx, logOutConfirmation)
	require.ErrorContains(t, err, "finish the log out")
	require.False(t, e.isLeaving())
	haltedWith(t, e, "start-failed", true)
	require.True(t, s.has(startFailedEvent()))
	require.FileExists(t, filepath.Join(dir, leavingFile))

	repair()
	require.NoError(t, e.Reconnect())
	<-e.Started()
	require.NoFileExists(t, filepath.Join(dir, leavingFile))
	in, err := e.LoggedIn(ctx)
	require.NoError(t, err)
	require.False(t, in)
}

func TestLogOutThatCannotStartStopsUntilRestart(t *testing.T) {
	e, net, _, s := openBreakable(t)
	net.startErr = errNoStart
	_, err := e.LogOut(ctx, logOutConfirmation)
	require.ErrorIs(t, err, errNoStart)
	require.False(t, e.isLeaving())
	haltedWith(t, e, "start-failed", true)
	require.False(t, s.has(localmatrix.Event{Type: "state", Status: "logged-out"}))
}
