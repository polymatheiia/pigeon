package instagram

import (
	"errors"

	"go.mau.fi/mautrix-meta/pkg/igconnector"
	"go.mau.fi/mautrix-meta/pkg/instameow"
	"go.mau.fi/mautrix-meta/pkg/messagix/dgw"
	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"
	"go.mau.fi/mautrix-meta/pkg/messagix/types"
	"go.mau.fi/mautrix-meta/pkg/messagix/useragent"

	"maunium.net/go/mautrix/bridgev2/status"

	"pigeon/engine/core"
	"pigeon/engine/localmatrix"
)

// Source is the first Instagram account, and the network's name.
const Source = "instagram"

// Profile is what core needs to run one Instagram account. source tags its
// events, such as "instagram2". Other engines share
// the process, so it takes over no logger.
//
// Connection states are read as Messenger's are (core.DefaultStateHalt): the
// connector family is the same, and its states have the same shape. A state that
// says the account is broken (a challenge, a checkpoint, consent, suspension,
// restricted content, cookies removed, a rejected session) stops it for good and
// is recorded; being offline stops it only until Reconnect; the client's own
// retries do not stop it. One state is Instagram's: the main stream that closed
// again and again is a connection that failed, not a warning, so it stops the
// engine until Reconnect and records nothing.
func Profile(source string) *core.Profile {
	return &core.Profile{
		Source:        source,
		SharedProcess: true,
		AccountErrors: []core.AccountError{
			{Err: httpclient.ErrCheckpointRequired, Code: "checkpoint"},
			{Err: httpclient.ErrChallengeRequired, Code: "challenge"},
			{Err: httpclient.ErrConsentRequired, Code: "consent"},
			{Err: httpclient.ErrAccountSuspended, Code: "suspended"},
			{Err: httpclient.ErrTokenInvalidated, Code: "logged-out"},
			{Err: httpclient.ErrRateLimited, Code: "rate-limited"},
			// Instagram answers this to a message it will not take, and to an
			// account it restricts. Its text is a bare code, so a log line is no
			// proof: only a returned one halts.
			{Err: types.ErrContentUnavailable, Code: "restricted", NotInLogs: true},
		},
		StateHalt:      stateHalt,
		RejectedSend:   func(err error) bool { return errors.Is(err, types.ErrContentUnavailable) },
		NeverLeft:      neverLeft,
		LoginUserAgent: useragent.UserAgent,
		// A shared post, reel or story is its caption and link.
		SharePreviews: true,
		// Instagram removes an unsent message with no line.
		RemoveUnsent: true,
	}
}

// stateHalt reads a connection state.
func stateHalt(evt localmatrix.Event) (code string, record, halt bool) {
	if evt.Type == "state" && status.BridgeStateErrorCode(evt.Detail) == igconnector.DGWMainStreamClosed {
		return evt.Detail, false, true
	}
	return core.DefaultStateHalt(evt)
}

// neverLeft says that creating a group failed before anything was sent.
func neverLeft(err error) bool {
	return errors.Is(err, dgw.ErrSocketNotOpen) || errors.Is(err, instameow.ErrClientIsNil)
}
