package mobile

import (
	"testing"

	"github.com/stretchr/testify/require"
)

// The app asks without a session, so the answer covers every network.
func TestLogInAgainNeedsCoversEveryNetwork(t *testing.T) {
	for code, want := range map[string]string{
		"logged-out": "login", "checkpoint": "check",
		"wa-logged-out": "login", "wa-main-device-gone": "login",
		"wa-unknown-logout": "login", "wa-not-logged-in": "login",
		"wa-unknown-permanent-error": "", "rate-limited": "", "": "",
	} {
		require.Equal(t, want, LogInAgainNeeds(code), code)
	}
}
