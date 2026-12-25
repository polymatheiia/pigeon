package core

import (
	"fmt"
	"testing"

	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"
	"go.mau.fi/mautrix-meta/pkg/messagix/loginerrors"
	"go.mau.fi/mautrix-meta/pkg/metaid"
	"maunium.net/go/mautrix/bridgev2/database"

	"pigeon/engine/fakenet"
)

// sameAccount are the cookies of the account that loggedIn logs in.
func sameAccount() map[string]string {
	return map[string]string{"c_user": "self", "xs": cookieSecret}
}

// loggedOut is an engine with a login and one chat, stopped with a recorded code.
func loggedOut(t *testing.T, code string) (*Engine, *fakenet.Network, string) {
	t.Helper()
	e, net, dir := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	onlyChat(t, e)
	e.halt(code)
	return e, net, dir
}

func requireHaltedWith(t *testing.T, e *Engine, want string) {
	t.Helper()
	is, code := e.Halted()
	require.True(t, is)
	require.Equal(t, want, code)
}

func TestLogInAgainKeepsTheChatsAndEndsTheHalt(t *testing.T) {
	e, net, dir := loggedOut(t, "logged-out")
	chatID := onlyChat(t, e).ID
	connects := net.Connects()

	step, err := e.LogInAgain(ctx, resumeConfirmation, "messenger")
	require.NoError(t, err)
	require.Equal(t, "cookies", step.Type)
	require.Equal(t, connects, net.Connects(), "the dead login was connected")
	// The bridge for the login is still starting, in the background. An owner
	// takes longer to log in than that does; this test does not.
	<-e.Started()
	requireHaltedWith(t, e, "logged-out")
	requireRefusesEverything(t, e, chatID)

	step, err = e.SubmitCookies(ctx, sameAccount(), fakenet.UserAgent)
	require.NoError(t, err)
	require.Equal(t, "user_input", step.Type)
	notHalted(t, e)
	step, err = e.SubmitInput(ctx, map[string]string{"history": "skip"})
	require.NoError(t, err)
	require.Equal(t, "complete", step.Type)

	require.Equal(t, chatID, onlyChat(t, e).ID)
	_, err = e.Send(ctx, chatID, "back")
	require.NoError(t, err)
	require.Equal(t, []string{"back"}, net.Sent())
	logins, err := e.br.DB.UserLogin.GetAllForUser(ctx, owner)
	require.NoError(t, err)
	require.Len(t, logins, 1)
	e.Close()
	notHalted(t, open(t, dir, net, nil))
}

func TestLogInAgainIsRefused(t *testing.T) {
	for _, code := range []string{"suspended", "rate-limited", "send-rejected"} {
		t.Run(code, func(t *testing.T) {
			e, _, _ := loggedOut(t, code)
			_, err := e.LogInAgain(ctx, resumeConfirmation, "messenger")
			require.ErrorIs(t, err, ErrHalted)
			requireHaltedWith(t, e, code)
		})
	}
	t.Run("without the confirmation", func(t *testing.T) {
		e, _, _ := loggedOut(t, "logged-out")
		_, err := e.LogInAgain(ctx, "yes", "messenger")
		require.ErrorContains(t, err, resumeConfirmation)
		_, err = e.SubmitCookies(ctx, sameAccount(), fakenet.UserAgent)
		require.ErrorIs(t, err, ErrHalted)
	})
	t.Run("after a stop that says nothing about the account", func(t *testing.T) {
		e, _, _ := loggedIn(t)
		e.haltUntilRestart("meta-connect-error")
		_, err := e.LogInAgain(ctx, resumeConfirmation, "messenger")
		require.Equal(t, ErrStopped, err)
		require.True(t, e.Reconnectable())
	})
	t.Run("while running", func(t *testing.T) {
		e, _, _ := loggedIn(t)
		_, err := e.LogInAgain(ctx, resumeConfirmation, "messenger")
		require.ErrorIs(t, err, ErrAlreadyLoggedIn)
		notHalted(t, e)
	})
}

// Its chats would land among the first account's.
func TestLogInAgainRefusesAnotherAccountBeforeTheNetwork(t *testing.T) {
	e, net, _ := loggedOut(t, "logged-out")
	_, err := e.LogInAgain(ctx, resumeConfirmation, "messenger")
	require.NoError(t, err)

	_, err = e.SubmitCookies(ctx, cookieValues(), fakenet.UserAgent)

	require.ErrorIs(t, err, ErrOtherAccount)
	require.Zero(t, net.CookieCalls())
	requireHaltedWith(t, e, "logged-out")
	_, err = e.SubmitCookies(ctx, sameAccount(), fakenet.UserAgent)
	require.NoError(t, err)
	notHalted(t, e)
}

func TestGivingUpLoggingInAgainStaysHalted(t *testing.T) {
	e, net, dir := loggedOut(t, "checkpoint")
	_, err := e.LogInAgain(ctx, resumeConfirmation, "messenger")
	require.NoError(t, err)
	// The screen was closed and opened again.
	step, err := e.LogInAgain(ctx, resumeConfirmation, "messenger")
	require.NoError(t, err)
	require.Equal(t, "cookies", step.Type)
	require.False(t, e.Reconnectable())
	require.ErrorIs(t, e.Reconnect(), ErrHalted)

	requireStaysHalted(t, e, net, dir, "checkpoint")
}

func TestWarningWhileLoggingInAgainReplacesTheHalt(t *testing.T) {
	e, net, dir := loggedOut(t, "logged-out")
	net.FailCookies(loginerrors.Checkpoint)
	_, err := e.LogInAgain(ctx, resumeConfirmation, "messenger")
	require.NoError(t, err)

	_, err = e.SubmitCookies(ctx, sameAccount(), fakenet.UserAgent)

	require.ErrorIs(t, err, ErrHalted)
	requireHaltedWith(t, e, loginerrors.Checkpoint.ErrCode)
	_, err = e.SubmitCookies(ctx, sameAccount(), fakenet.UserAgent)
	require.ErrorIs(t, err, ErrHalted)
	require.Equal(t, 1, net.CookieCalls())
	requireStaysHalted(t, e, net, dir, loginerrors.Checkpoint.ErrCode)
}

// Reconnect would connect the login that is dead.
func TestBeingOfflineWhileLoggingInAgainGoesBackToTheHalt(t *testing.T) {
	e, net, _ := loggedOut(t, "logged-out")
	net.FailCookies(fmt.Errorf("%w: dial tcp", httpclient.ErrRequestFailed))
	_, err := e.LogInAgain(ctx, resumeConfirmation, "messenger")
	require.NoError(t, err)

	_, err = e.SubmitCookies(ctx, sameAccount(), fakenet.UserAgent)

	require.ErrorIs(t, err, ErrHalted)
	requireHaltedWith(t, e, "logged-out")
	require.False(t, e.Reconnectable())
	net.FailCookies(nil)
	_, err = e.LogInAgain(ctx, resumeConfirmation, "messenger")
	require.NoError(t, err)
	_, err = e.SubmitCookies(ctx, sameAccount(), fakenet.UserAgent)
	require.NoError(t, err)
	notHalted(t, e)
}

// The new login is saved by then, as in a first login.
func TestKillAfterTheCookiesOfLoggingInAgain(t *testing.T) {
	e, net, dir := loggedOut(t, "logged-out")
	_, err := e.LogInAgain(ctx, resumeConfirmation, "messenger")
	require.NoError(t, err)
	_, err = e.SubmitCookies(ctx, sameAccount(), fakenet.UserAgent)
	require.NoError(t, err)
	e.Close()
	connects := net.Connects()

	notHalted(t, open(t, dir, net, nil))

	require.Equal(t, connects+1, net.Connects())
}

func TestResumeWhileLoggingInAgain(t *testing.T) {
	e, net, _ := loggedOut(t, "checkpoint")
	_, err := e.LogInAgain(ctx, resumeConfirmation, "messenger")
	require.NoError(t, err)
	connects := net.Connects()

	require.NoError(t, e.Resume(resumeConfirmation))
	<-e.Started()

	notHalted(t, e)
	require.Equal(t, connects+1, net.Connects())
	_, err = e.StartLogin(ctx, "messenger")
	require.ErrorIs(t, err, ErrAlreadyLoggedIn)
}

func TestCookiesOfTheSameAccount(t *testing.T) {
	facebook := &database.UserLogin{ID: "100", Metadata: &metaid.UserLoginMetadata{}}
	instagram := &database.UserLogin{ID: "100", Metadata: &metaid.UserLoginMetadata{IGID: "200"}}
	require.True(t, isAccountOf(facebook, map[string]string{"c_user": "100"}))
	require.False(t, isAccountOf(facebook, map[string]string{"c_user": "101"}))
	require.True(t, isAccountOf(instagram, map[string]string{"ds_user_id": "200"}))
	require.False(t, isAccountOf(instagram, map[string]string{"ds_user_id": "100"}))
	require.False(t, isAccountOf(facebook, map[string]string{"ds_user_id": ""}))
}

func TestWhatALogInAgainNeeds(t *testing.T) {
	for code, want := range map[string]string{
		"logged-out": "login", "meta-not-logged-in": "login",
		"checkpoint": "check", "consent": "check", "fb-checkpoint-required": "check", "login-failed": "check",
		"suspended": "", "rate-limited": "", "send-rejected": "", "wa-unknown-permanent-error": "", "": "",
	} {
		require.Equal(t, want, LogInAgainNeeds(code), code)
	}
}
