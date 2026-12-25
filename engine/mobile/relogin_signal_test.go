//go:build signal

package mobile

import (
	"testing"

	"github.com/stretchr/testify/require"
)

func TestLogInAgainNeedsCoversSignal(t *testing.T) {
	require.Equal(t, "login", LogInAgainNeeds("signal-logged-out"))
	require.Equal(t, "login", LogInAgainNeeds("signal-not-logged-in"))
	require.Empty(t, LogInAgainNeeds("signal-rate-limited"))
}
