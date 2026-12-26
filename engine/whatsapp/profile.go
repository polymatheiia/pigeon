package whatsapp

import (
	"cmp"
	"errors"
	"strings"

	"go.mau.fi/mautrix-whatsapp/pkg/connector"
	"go.mau.fi/mautrix-whatsapp/pkg/waid"
	"go.mau.fi/whatsmeow"
	"go.mau.fi/whatsmeow/types"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/bridgeconfig"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/bridgev2/status"

	"pigeon/engine/core"
	"pigeon/engine/localmatrix"
)

// connectFailurePrefix starts the code of a connect failure that WhatsApp's
// server reported, followed by its number.
const connectFailurePrefix = "wa-connect-failure-"

// Profile is what core needs to run one WhatsApp account. source tags its events,
// such as "whatsapp1". Accounts share the process, so none takes over its
// logger.
func Profile(source string) *core.Profile {
	return &core.Profile{
		Source:        source,
		SharedProcess: true,
		// WhatsApp unlinked this phone: its connector's codes.
		LogInAgain: map[string]string{
			"wa-logged-out":       core.NeedsLogin,
			"wa-main-device-gone": core.NeedsLogin,
			"wa-unknown-logout":   core.NeedsLogin,
			"wa-not-logged-in":    core.NeedsLogin,
		},
		AccountErrors: []core.AccountError{
			{Err: whatsmeow.ErrIQRateOverLimit, Code: "rate-limited"},
			{Err: connector.ErrRateLimitedByWhatsApp, Code: "rate-limited"},
			// whatsmeow logs these for group info after a removal and for hidden
			// profile pictures: only a returned one halts.
			{Err: whatsmeow.ErrIQForbidden, Code: "forbidden", NotInLogs: true},
			{Err: whatsmeow.ErrIQNotAuthorized, Code: "forbidden", NotInLogs: true},
		},
		RejectedSend: func(err error) bool { return errors.Is(err, whatsmeow.ErrServerReturnedError) },
		StateHalt:    stateHalt,
		CheckInput:   checkInput,
		IsAccountOf:  isAccountOf,
		Backfill:     backfill(),
		Lookup:       lookup,
		// The search answers from the contacts the phone shared: no request.
		LocalSearch: true,
		NeverLeft:   neverLeft,
		// The connector names a group in the request that creates it.
		GroupNamed: true,
		// WhatsApp has no folder for requests: a stranger's chat is one.
		Requests: func(br *bridgev2.Bridge) localmatrix.RequestPolicy { return NewRequests(br, contactsOf) },
		// Declining a ringing call is the one call node sent from here (whatsmeow's RejectCall).
		RejectCall: rejectCall,
		Encrypted:  encrypted,
		// The number is the answer that makes WhatsApp send a code.
		CodeRequestStep: connector.LoginStepIDPhoneNumber,
	}
}

// encrypted is true for people and groups. Meta's assistants and channels are
// read by the company.
func encrypted(chat networkid.PortalID) bool {
	jid, err := waid.ParsePortalID(chat)
	if err != nil || jid.IsBot() {
		return false
	}
	return jid.Server == types.DefaultUserServer || jid.Server == types.HiddenUserServer || jid.Server == types.GroupServer
}

// stateHalt reads the code of a connection state. The account warnings stop
// the account for good; a failure that only the connection explains stops it
// until the owner taps Reconnect; the rest is the client retrying, which it does
// with a pause that grows.
func stateHalt(evt localmatrix.Event) (code string, record, halt bool) {
	if evt.Type != "state" {
		return "", false, false
	}
	switch status.BridgeStateErrorCode(evt.Detail) {
	case connector.WALoggedOut, connector.WAMainDeviceGone, connector.WAUnknownLogout, connector.WANotLoggedIn,
		connector.WATemporaryBan, connector.WAClientOutdated, connector.WAStreamReplaced:
		return evt.Detail, true, true
	case connector.WAConnectionFailed, connector.WAStreamError:
		return evt.Detail, false, true
	case connector.WADisconnected, connector.WAKeepaliveTimeout, connector.WAConnecting,
		connector.WAPhoneOffline, connector.WANotConnected:
		return "", false, false
	}
	if number, ok := strings.CutPrefix(evt.Detail, connectFailurePrefix); ok {
		// The server could not serve us just now; the account is fine.
		return evt.Detail, number != "500" && number != "503", true
	}
	// A code that is not known, on a state that says the account is broken: the
	// safe side is to stop.
	if evt.Status == string(status.StateBadCredentials) || evt.Status == string(status.StateUnknownError) {
		return cmp.Or(evt.Detail, evt.Status), true, true
	}
	return "", false, false
}

// backfill is how much of the history the phone handed over a chat shows when
// it is created, and how Load older pages through the rest. Both read the
// connector's own tables, so neither asks the phone for anything. The queue
// fetches nothing by itself: MaxBatches is 0.
func backfill() *bridgeconfig.BackfillConfig {
	return &bridgeconfig.BackfillConfig{
		Enabled:            true,
		MaxInitialMessages: 30,
		MaxCatchupMessages: 50,
		Queue: bridgeconfig.BackfillQueueConfig{
			Enabled:    true,
			Manual:     true,
			BatchSize:  30,
			MaxBatches: 0,
		},
	}
}
