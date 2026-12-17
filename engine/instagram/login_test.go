package instagram_test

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
	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"
	"go.mau.fi/mautrix-meta/pkg/messagix/loginerrors"
	"go.mau.fi/mautrix-meta/pkg/messagix/useragent"

	"unifiedmessenger/engine/core"
	"unifiedmessenger/engine/fakeig"
)

const secret = "SECRETCOOKIEVALUE123"

var good = map[string]string{"sessionid": secret, "csrftoken": "csrf", "ds_user_id": "1", "mid": "m"}

func loggedOut(t *testing.T) *account {
	t.Helper()
	return openAccount(t, t.TempDir(), fakeig.New())
}

func start(t *testing.T, a *account) core.Step {
	t.Helper()
	step, err := a.e.StartLogin(ctx, instagramFlow)
	require.NoError(t, err)
	return step
}

const instagramFlow = "instagram"

func TestCookieStepAsksForInstagramCookies(t *testing.T) {
	a := loggedOut(t)
	step := start(t, a)

	assert.Equal(t, "cookies", step.Type)
	required := map[string]bool{}
	for _, c := range step.Cookies {
		assert.Equal(t, "instagram.com", c.Domain)
		required[c.ID] = c.Required
	}
	assert.Equal(t, map[string]bool{"sessionid": true, "csrftoken": true, "ds_user_id": true}, required)
	// The web login looks like the requests that follow it.
	assert.Equal(t, useragent.UserAgent, step.UserAgent)
}

func TestMissingRequiredCookieNeverReachesTheNetwork(t *testing.T) {
	a := loggedOut(t)
	start(t, a)
	_, err := a.e.SubmitCookies(ctx, map[string]string{"sessionid": secret, "ds_user_id": "1"}, "UA")
	require.Error(t, err)
	assert.Contains(t, err.Error(), "csrftoken")
	assert.NotContains(t, err.Error(), secret)
	assert.Equal(t, 0, a.net.CookieCalls())
}

func TestCookiesReachTheNetworkOnceWithTheUserAgent(t *testing.T) {
	a := loggedOut(t)
	step := start(t, a)
	done, err := a.e.SubmitCookies(ctx, good, step.UserAgent)
	require.NoError(t, err)
	assert.Equal(t, "complete", done.Type)

	assert.Equal(t, 1, a.net.CookieCalls())
	agent, cookies := a.net.LoginRequest()
	assert.Equal(t, useragent.UserAgent, agent)
	assert.Equal(t, secret, cookies["sessionid"])
}

// Other cookies of the page stay with the phone: only the step's are handed on.
func TestOnlyTheStepsCookiesAreHandedOn(t *testing.T) {
	a := loggedOut(t)
	start(t, a)
	_, err := a.e.SubmitCookies(ctx, map[string]string{"sessionid": "s", "csrftoken": "c", "ds_user_id": "1", "other": "x", "datr": "y"}, "UA")
	require.NoError(t, err)
	_, cookies := a.net.LoginRequest()
	assert.NotContains(t, cookies, "other")
	assert.NotContains(t, cookies, "datr")
}

func TestLoginCompletesWithoutHistoryStep(t *testing.T) {
	a := loggedOut(t)
	start(t, a)
	done, err := a.e.SubmitCookies(ctx, good, "UA")
	require.NoError(t, err)
	assert.Equal(t, "complete", done.Type)

	in, err := a.e.LoggedIn(ctx)
	require.NoError(t, err)
	assert.True(t, in)
	set, err := a.e.HistorySetUp(ctx)
	require.NoError(t, err)
	assert.False(t, set, "Instagram has no encrypted history")
}

func TestFailedLoginHaltsOnAnAccountError(t *testing.T) {
	for name, c := range map[string]struct {
		err  error
		code string
	}{
		"checkpoint": {httpclient.ErrCheckpointRequired, "checkpoint"},
		"challenge":  {httpclient.ErrChallengeRequired, "challenge"},
		"suspended":  {httpclient.ErrAccountSuspended, "suspended"},
		"limited":    {httpclient.ErrRateLimited, "rate-limited"},
		"consent":    {httpclient.ErrConsentRequired, "consent"},
	} {
		t.Run(name, func(t *testing.T) {
			a := loggedOut(t)
			start(t, a)
			a.net.FailCookies(c.err)
			_, err := a.e.SubmitCookies(ctx, good, "UA")
			require.Error(t, err)
			a.waitHalted(t, c.code)
			assert.True(t, a.recorded())
			assert.Equal(t, 1, a.net.CookieCalls(), "nothing was tried again")
			_, err = a.e.StartLogin(ctx, instagramFlow)
			assert.ErrorIs(t, err, core.ErrHalted)
		})
	}
}

func TestLoginErrorFromTheLibraryHalts(t *testing.T) {
	a := loggedOut(t)
	start(t, a)
	a.net.FailCookies(loginerrors.Checkpoint)
	_, err := a.e.SubmitCookies(ctx, good, "UA")
	require.Error(t, err)
	halted, _ := a.e.Halted()
	assert.True(t, halted)
}

func TestLoginIsOnlyPossibleOnce(t *testing.T) {
	a := loggedOut(t)
	start(t, a)
	_, err := a.e.SubmitCookies(ctx, good, "UA")
	require.NoError(t, err)
	_, err = a.e.StartLogin(ctx, instagramFlow)
	assert.ErrorIs(t, err, core.ErrAlreadyLoggedIn)
}

func TestDoubleSubmitReachesNetworkOnce(t *testing.T) {
	a := loggedOut(t)
	start(t, a)
	release := a.net.HoldCookies()
	var wg sync.WaitGroup
	errs := make(chan error, 2)
	for range 2 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			_, err := a.e.SubmitCookies(ctx, good, "UA")
			errs <- err
		}()
	}
	require.Eventually(t, func() bool { return len(errs) == 1 }, 5*time.Second, 5*time.Millisecond)
	assert.ErrorIs(t, <-errs, core.ErrLoginBusy)
	release()
	wg.Wait()
	assert.NoError(t, <-errs)
	assert.Equal(t, 1, a.net.CookieCalls())
}

func TestLoginMakesNoRequestBeforeCookies(t *testing.T) {
	a := loggedOut(t)
	start(t, a)
	assert.Equal(t, 0, a.net.CookieCalls())
	assert.Equal(t, 0, a.net.Connects())
}

func TestCookieValuesStayOutOfTheLog(t *testing.T) {
	a := loggedOut(t)
	start(t, a)
	_, err := a.e.SubmitCookies(ctx, good, "UA")
	require.NoError(t, err)
	a.net.Deliver("c1", "m1", "bob", "hi")
	a.chat2(t)
	a.e.Close()

	entries, err := os.ReadDir(a.dir)
	require.NoError(t, err)
	for _, entry := range entries {
		if entry.IsDir() {
			continue
		}
		data, err := os.ReadFile(filepath.Join(a.dir, entry.Name()))
		require.NoError(t, err)
		if strings.HasSuffix(entry.Name(), ".log") {
			assert.NotContains(t, string(data), secret, entry.Name())
		}
	}
}

// chat2 waits for a chat after a delivery that was already made.
func (a *account) chat2(t *testing.T) {
	t.Helper()
	require.Eventually(t, func() bool {
		chats, err := a.e.Chats(context.Background())
		return err == nil && len(chats) == 1
	}, 5*time.Second, 10*time.Millisecond)
}
