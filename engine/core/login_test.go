package core

import (
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"
	"go.mau.fi/mautrix-meta/pkg/messagix/loginerrors"
	"maunium.net/go/mautrix/bridgev2"

	"unifiedmessenger/engine/fakenet"
)

const (
	cookieUser   = "SECRET-USER-COOKIE"
	cookieSecret = "SECRET-SESSION-COOKIE"
	wrongPIN     = "428517"
)

func cookieValues() map[string]string {
	return map[string]string{"c_user": cookieUser, "xs": cookieSecret}
}

func freshEngine(t *testing.T) (*Engine, *fakenet.Network, string) {
	t.Helper()
	dir, net := t.TempDir(), fakenet.New()
	return open(t, dir, net, nil), net, dir
}

// toRestoreStep goes through the cookie step.
func toRestoreStep(t *testing.T, e *Engine) Step {
	t.Helper()
	_, err := e.StartLogin(ctx, "messenger")
	require.NoError(t, err)
	step, err := e.SubmitCookies(ctx, cookieValues(), fakenet.UserAgent)
	require.NoError(t, err)
	return step
}

func toPINStep(t *testing.T, e *Engine) Step {
	t.Helper()
	toRestoreStep(t, e)
	step, err := e.SubmitInput(ctx, map[string]string{"history": "restore"})
	require.NoError(t, err)
	return step
}

func historySetUp(t *testing.T, e *Engine) bool {
	t.Helper()
	done, err := e.HistorySetUp(ctx)
	require.NoError(t, err)
	return done
}

func notHalted(t *testing.T, e *Engine) {
	t.Helper()
	halted, code := e.Halted()
	require.False(t, halted, code)
}

func TestFullLogin(t *testing.T) {
	e, net, _ := freshEngine(t)

	step, err := e.StartLogin(ctx, "messenger")
	require.NoError(t, err)
	assert.Equal(t, Step{
		Type: "cookies", ID: "fi.mau.meta.cookies", Instructions: "Sign in",
		URL: "https://fake.test/", UserAgent: fakenet.UserAgent, WaitForURLPattern: "^https://fake\\.test/t/",
		Cookies: []Cookie{
			{ID: "c_user", Name: "c_user", Domain: "fake.test", Required: true},
			{ID: "xs", Name: "xs", Domain: "fake.test", Required: true},
		},
	}, step)

	extra := cookieValues()
	extra["unrelated"] = "x"
	step, err = e.SubmitCookies(ctx, extra, step.UserAgent)
	require.NoError(t, err)
	assert.Equal(t, "fi.mau.meta.history_restore", step.ID)
	assert.Equal(t, []Field{{ID: "history", Name: "Encrypted chat history", Type: "select", Options: []string{"restore", "skip"}}}, step.Fields)
	userAgent, sent := net.LoginRequest()
	assert.Equal(t, fakenet.UserAgent, userAgent)
	assert.Equal(t, cookieValues(), sent, "only the cookies the step asked for")

	step, err = e.SubmitInput(ctx, map[string]string{"history": "restore"})
	require.NoError(t, err)
	assert.Equal(t, "fi.mau.meta.history_pin", step.ID)
	assert.False(t, historySetUp(t, e))

	step, err = e.SubmitInput(ctx, map[string]string{"pin": fakenet.PIN})
	require.NoError(t, err)
	assert.Equal(t, "complete", step.Type)
	assert.True(t, historySetUp(t, e))
	notHalted(t, e)
	_, err = e.StartLogin(ctx, "messenger")
	assert.ErrorIs(t, err, ErrAlreadyLoggedIn)
}

func TestSkipHistory(t *testing.T) {
	e, net, _ := freshEngine(t)
	toPINStep(t, e)

	step, err := e.SubmitInput(ctx, map[string]string{"history": "skip"})
	require.NoError(t, err)

	assert.Equal(t, "complete", step.Type)
	assert.False(t, historySetUp(t, e))
	assert.Zero(t, net.PINTries())
}

func TestWrongPIN(t *testing.T) {
	e, net, _ := freshEngine(t)
	toPINStep(t, e)

	step, err := e.SubmitInput(ctx, map[string]string{"pin": wrongPIN})

	require.NoError(t, err)
	assert.Equal(t, "fi.mau.meta.history_pin", step.ID)
	assert.Equal(t, "2 attempts left", step.Instructions)
	assert.Equal(t, 1, net.PINTries())
	notHalted(t, e)
}

func TestBadInputNeverReachesTheNetwork(t *testing.T) {
	e, net, _ := freshEngine(t)
	_, err := e.SubmitInput(ctx, map[string]string{"pin": fakenet.PIN})
	assert.Error(t, err, "no login running")
	_, err = e.StartLogin(ctx, "no-such-flow")
	assert.Error(t, err)

	_, err = e.StartLogin(ctx, "messenger")
	require.NoError(t, err)
	_, err = e.SubmitCookies(ctx, map[string]string{"c_user": cookieUser, "xs": ""}, fakenet.UserAgent)
	assert.ErrorContains(t, err, "xs")
	assert.Zero(t, net.CookieCalls())
	_, err = e.SubmitCookies(ctx, cookieValues(), fakenet.UserAgent)
	require.NoError(t, err)

	for _, input := range []map[string]string{{}, {"history": "later"}, {"pin": fakenet.PIN}} {
		_, err = e.SubmitInput(ctx, input)
		assert.Error(t, err, "restore step, %v", input)
	}
	_, err = e.SubmitInput(ctx, map[string]string{"history": "restore"})
	require.NoError(t, err)
	for _, pin := range []string{"", "12345", "1234567", "12345a"} {
		_, err = e.SubmitInput(ctx, map[string]string{"pin": pin})
		assert.Error(t, err, "pin %q", pin)
	}

	assert.Zero(t, net.PINTries())
	assert.False(t, historySetUp(t, e))
	notHalted(t, e)
}

func TestLoginErrorHalts(t *testing.T) {
	for name, fail := range map[string]func(*testing.T, *Engine, *fakenet.Network) error{
		"checkpoint": func(t *testing.T, e *Engine, net *fakenet.Network) error {
			net.FailCookies(loginerrors.Checkpoint)
			_, err := e.StartLogin(ctx, "messenger")
			require.NoError(t, err)
			_, err = e.SubmitCookies(ctx, cookieValues(), fakenet.UserAgent)
			return err
		},
		"unknown error": func(t *testing.T, e *Engine, net *fakenet.Network) error {
			net.FailCookies(errors.New("something else"))
			_, err := e.StartLogin(ctx, "messenger")
			require.NoError(t, err)
			_, err = e.SubmitCookies(ctx, cookieValues(), fakenet.UserAgent)
			return err
		},
		"attempts exhausted": func(t *testing.T, e *Engine, net *fakenet.Network) error {
			net.SetPINAttempts(1)
			toPINStep(t, e)
			_, err := e.SubmitInput(ctx, map[string]string{"pin": wrongPIN})
			return err
		},
		"only logged": func(t *testing.T, e *Engine, net *fakenet.Network) error {
			net.LogOnPIN(httpclient.ErrCheckpointRequired)
			toPINStep(t, e)
			_, err := e.SubmitInput(ctx, map[string]string{"pin": wrongPIN})
			return err
		},
	} {
		t.Run(name, func(t *testing.T) {
			e, net, dir := freshEngine(t)

			err := fail(t, e, net)

			assert.ErrorIs(t, err, ErrHalted)
			halted, code := e.Halted()
			assert.True(t, halted)
			assert.NotEmpty(t, code)
			_, err = e.SubmitInput(ctx, map[string]string{"pin": fakenet.PIN})
			assert.ErrorIs(t, err, ErrHalted)
			e.Close()
			reopened := open(t, dir, net, nil)
			halted, _ = reopened.Halted()
			assert.True(t, halted)
			_, err = reopened.StartLogin(ctx, "messenger")
			assert.ErrorIs(t, err, ErrHalted)
		})
	}
}

// Being offline says nothing about the account: the next start can log in.
func TestLoginTransportFailureHaltsUntilRestart(t *testing.T) {
	for name, cause := range map[string]error{
		"request":      fmt.Errorf("%w: %w", httpclient.ErrRequestFailed, errors.New("dial tcp: network is unreachable")),
		"response":     fmt.Errorf("%w: %w", httpclient.ErrResponseReadFailed, io.ErrUnexpectedEOF),
		"server error": fmt.Errorf("%w %d", httpclient.ErrUnexpectedError, 503),
	} {
		t.Run(name, func(t *testing.T) {
			e, net, dir := freshEngine(t)
			// The shape mautrix-meta gives a failed page load.
			net.FailCookies(fmt.Errorf("%w: %w", loginerrors.Unknown.WithInternalError(cause), cause))
			_, err := e.StartLogin(ctx, "messenger")
			require.NoError(t, err)

			_, err = e.SubmitCookies(ctx, cookieValues(), fakenet.UserAgent)

			assert.ErrorIs(t, err, ErrHalted)
			assert.NotContains(t, err.Error(), "account warning")
			halted, _ := e.Halted()
			require.True(t, halted)
			_, err = e.StartLogin(ctx, "messenger")
			assert.ErrorIs(t, err, ErrHalted)
			e.Close()
			net.FailCookies(nil)
			reopened := open(t, dir, net, nil)
			notHalted(t, reopened)
			toRestoreStep(t, reopened)
		})
	}
}

func TestSecondSubmitIsRefusedWhileOneRuns(t *testing.T) {
	e, net, _ := freshEngine(t)
	toPINStep(t, e)
	release := net.HoldPIN()
	done := make(chan error, 1)
	go func() {
		_, err := e.SubmitInput(ctx, map[string]string{"pin": wrongPIN})
		done <- err
	}()
	require.Eventually(t, func() bool { return net.PINTries() == 1 }, 5*time.Second, time.Millisecond)

	second := make(chan error, 1)
	go func() {
		_, err := e.SubmitInput(ctx, map[string]string{"pin": wrongPIN})
		second <- err
	}()

	select {
	case err := <-second:
		assert.ErrorIs(t, err, ErrLoginBusy)
	case <-time.After(5 * time.Second):
		t.Error("the second submit waited for the first")
	}
	release()
	require.NoError(t, <-done)
	assert.Equal(t, 1, net.PINTries())
}

func TestKillBetweenCookiesAndPIN(t *testing.T) {
	e, net, dir := freshEngine(t)
	toRestoreStep(t, e)
	e.Close()

	reopened := open(t, dir, net, nil)

	assert.False(t, historySetUp(t, reopened))
	_, err := reopened.StartLogin(ctx, "messenger")
	assert.ErrorIs(t, err, ErrAlreadyLoggedIn)
	_, err = reopened.SubmitInput(ctx, map[string]string{"pin": fakenet.PIN})
	assert.Error(t, err)
	assert.Zero(t, net.PINTries())
	notHalted(t, reopened)
}

func TestLoginSecretsAreNotLeaked(t *testing.T) {
	e, net, dir := freshEngine(t)
	net.SetPINAttempts(2)
	toPINStep(t, e)
	var failures []error
	_, err := e.SubmitInput(ctx, map[string]string{"pin": "90817"})
	failures = append(failures, err)
	_, err = e.SubmitInput(ctx, map[string]string{"pin": wrongPIN})
	require.NoError(t, err)
	_, err = e.SubmitInput(ctx, map[string]string{"pin": wrongPIN})
	failures = append(failures, err)
	e.Close()

	logged, err := os.ReadFile(filepath.Join(dir, "engine.log"))
	require.NoError(t, err)
	require.NotEmpty(t, logged)
	text := string(logged)
	for _, failure := range failures {
		require.Error(t, failure)
		text += failure.Error()
	}
	for _, secret := range []string{cookieUser, cookieSecret, fakenet.PIN, wrongPIN, "90817"} {
		assert.NotContains(t, text, secret)
	}
}

func TestLoggedIn(t *testing.T) {
	e, _, dir := freshEngine(t)
	loggedIn := func(e *Engine) bool {
		t.Helper()
		in, err := e.LoggedIn(ctx)
		require.NoError(t, err)
		return in
	}
	require.False(t, loggedIn(e))
	toRestoreStep(t, e)
	require.True(t, loggedIn(e))

	// The app has to know this while halted and after a restart.
	e.halt("checkpoint")
	require.True(t, loggedIn(e))
	e.Close()
	require.True(t, loggedIn(open(t, dir, fakenet.New(), nil)))
}

func TestConvertStepShowsACodeAndRefusesAQR(t *testing.T) {
	step, err := convertStep(&bridgev2.LoginStep{
		Type: bridgev2.LoginStepTypeDisplayAndWait, StepID: "code",
		DisplayAndWaitParams: &bridgev2.LoginDisplayAndWaitParams{Type: bridgev2.LoginDisplayTypeCode, Data: "ABCD-1234"},
	})
	require.NoError(t, err)
	assert.Equal(t, "display_and_wait", step.Type)
	assert.Equal(t, "code", step.Display)
	assert.Equal(t, "ABCD-1234", step.DisplayData)

	for _, kind := range []bridgev2.LoginDisplayType{bridgev2.LoginDisplayTypeQR, bridgev2.LoginDisplayTypeEmoji, bridgev2.LoginDisplayTypeNothing} {
		_, err = convertStep(&bridgev2.LoginStep{
			Type:                 bridgev2.LoginStepTypeDisplayAndWait,
			DisplayAndWaitParams: &bridgev2.LoginDisplayAndWaitParams{Type: kind, Data: "secret-data"},
		})
		require.Error(t, err, "display %q", kind)
		assert.NotContains(t, err.Error(), "secret-data")
	}
	_, err = convertStep(&bridgev2.LoginStep{Type: bridgev2.LoginStepTypeDisplayAndWait})
	require.Error(t, err)
}
