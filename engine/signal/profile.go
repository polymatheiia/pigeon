//go:build signal

package signal

import (
	"cmp"
	"strings"

	"go.mau.fi/mautrix-signal/pkg/signalmeow"
	"maunium.net/go/mautrix/bridgev2/bridgeconfig"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/bridgev2/status"

	"pigeon/engine/core"
	"pigeon/engine/localmatrix"
)

// Source is the name of the one Signal account.
const Source = "signal"

// Profile is what core needs to run a Signal account. source tags its events.
func Profile(source string) *core.Profile {
	return &core.Profile{
		Source:        source,
		SharedProcess: true,
		// Signal unlinked this phone.
		LogInAgain: map[string]string{
			"signal-logged-out":    core.NeedsLogin,
			"signal-not-logged-in": core.NeedsLogin,
		},
		AccountErrors: []core.AccountError{
			// Also what a request for a captcha comes as.
			{Err: signalmeow.ErrRateLimited, Code: "rate-limited"},
			{Err: signalmeow.RateLimitError, Code: "rate-limited"},
			{Err: signalmeow.DeprecatedVersionError, Code: "client-outdated"},
		},
		RejectedSend: func(error) bool { return false },
		StateHalt:    stateHalt,
		QRLogin:      true,
		// A backfill makes the linking ask the phone to hand over its history.
		Backfill: &bridgeconfig.BackfillConfig{
			Enabled:            true,
			MaxInitialMessages: 30,
			MaxCatchupMessages: 50,
			Queue:              bridgeconfig.BackfillQueueConfig{Enabled: true, Manual: true, BatchSize: 30},
		},
		// The search answers from the contacts the phone shared: no request.
		LocalSearch: true,
		// The connector names a group in the request that creates it.
		GroupNamed:   true,
		HideViewOnce: true,
		// The history from the phone, while it is read.
		TempFiles: "signalmeow-transfer-archive-*",
		Encrypted: func(networkid.PortalID) bool { return true },
	}
}

// stateHalt reads the code of a connection state. An unlinked device and a
// slowdown stop the account for good, a failed connection until the owner taps
// Reconnect; the rest is the client retrying, with a pause that grows.
func stateHalt(evt localmatrix.Event) (code string, record, halt bool) {
	if evt.Type != "state" {
		return "", false, false
	}
	// The server refuses a version that is too old; the library only retries.
	if strings.Contains(evt.GoError, "websocket: 499") {
		return "client-outdated", true, true
	}
	switch evt.Detail {
	case "signal-logged-out", "signal-not-logged-in", "signal-rate-limited":
		return evt.Detail, true, true
	case "signal-connection-failed":
		return evt.Detail, false, true
	// The last one is a reminder that the phone has to come online.
	case "signal-disconnected", "signal-connect-failed", "signal-connection-error", "signal-server-error",
		"signal-idle-primary-device":
		return "", false, false
	}
	// A code that is not known, on a state that says the account is broken: the
	// safe side is to stop.
	if evt.Status == string(status.StateBadCredentials) || evt.Status == string(status.StateUnknownError) {
		return cmp.Or(evt.Detail, evt.Status), true, true
	}
	return "", false, false
}
