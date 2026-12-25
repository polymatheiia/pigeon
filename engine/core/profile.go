package core

import (
	"cmp"
	"context"
	"errors"
	"strings"

	"go.mau.fi/mautrix-meta/pkg/connector"
	"go.mau.fi/mautrix-meta/pkg/messagix"
	"go.mau.fi/mautrix-meta/pkg/messagix/dgw"
	"go.mau.fi/mautrix-meta/pkg/messagix/httpclient"
	"go.mau.fi/mautrix-meta/pkg/metaid"
	"go.mau.fi/whatsmeow"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/bridgeconfig"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/bridgev2/status"

	"pigeon/engine/localmatrix"
)

// Profile is what differs between networks. A field left nil or empty means
// Messenger's behaviour.
type Profile struct {
	// Source tags every event: Event.Network. "" leaves events untagged.
	Source string
	// SharedProcess means that other engines run in this process: this one does
	// not take over the process-wide logger and level.
	SharedProcess bool
	// TakeMissed gets the messages that came while the engine was off, as
	// Messenger always does.
	TakeMissed bool
	// ChatsListed says that a login has listed all its chats, which TakeMissed
	// waits for. Nil: what Messenger's login notes.
	ChatsListed func(*database.UserLogin) bool
	// LogInAgain are the halts only this network has that a new login ends, by
	// code, with what LogInAgainNeeds returns for each.
	LogInAgain map[string]string
	// AccountErrors replaces the list of errors after which nothing more is sent.
	AccountErrors []AccountError
	// RejectedSend says that an error is a refusal of a message, which can be the
	// only sign of a restriction (halt "send-rejected").
	RejectedSend func(error) bool
	// StateHalt decides what a connection state means for the account: whether
	// it stops the engine, and whether the stop is recorded on disk (code is the
	// reason then). Unrecorded stops end with Reconnect or a restart.
	StateHalt func(localmatrix.Event) (code string, record, halt bool)
	// Backfill replaces the bridge's history settings. Nil: no initial messages.
	// The queue's delay stays the engine's.
	Backfill *bridgeconfig.BackfillConfig
	// Requests makes the policy that says which chats are message requests, for a
	// network that has no such folder. Accepting and deleting one then needs
	// no network. Nil: the network's own flag, which Messenger has.
	Requests func(*bridgev2.Bridge) localmatrix.RequestPolicy
	// CheckInput checks the answer to a user_input step before it reaches the
	// network, and returns what to hand over. Nil: the PIN and history check.
	CheckInput func(Step, map[string]string) (map[string]string, error)
	// IsAccountOf says that the answer to a login step belongs to the account that
	// was logged in before. Nil: the account ID in Meta's cookies.
	IsAccountOf func(login *database.UserLogin, values map[string]string) bool
	// QRLogin says that the login shows a QR code to scan with the network's own
	// app. Each start reaches the network and is limited as a pairing code is, and
	// whose account was scanned is known only afterwards.
	QRLogin bool
	// CodeRequestStep is the ID of the user_input step whose answer asks the
	// network for a pairing code. Such an answer is limited, and kept from
	// reaching the network when it is too soon or too often. "": no step.
	CodeRequestStep string
	// NeverLeft says that an error of creating a group means the request never
	// left. Nil: Messenger's list.
	NeverLeft func(error) bool
	// GroupNamed says that the network names a group when it creates it, so that
	// no second request renames it.
	GroupNamed bool
	// Lookup recognises a search query as something to look up on the network,
	// such as a phone number, and returns the person's ID. It is asked only when
	// the network's own search finds nobody, and offers the person without any
	// request. Starting a chat with them asks the network, paced by the limits
	// of lookups.
	Lookup func(query string) (personID string, ok bool)
	// LocalSearch says that the network's user search is answered without a
	// request, so that it is not paced.
	LocalSearch bool
	// LoginUserAgent is what a cookies step asks the web login to send as when the
	// network names none, so that the login looks like the requests that follow.
	LoginUserAgent string
	// SharePreviews makes a shared post or link a text of its caption and link,
	// with no preview image to fetch.
	SharePreviews bool
	// TempFiles is the pattern of the names of the network's temporary files,
	// which are removed at open and at log out. "": none.
	TempFiles string
	// HideViewOnce keeps only a line of a view-once message.
	HideViewOnce bool
	// RejectCall turns down the call that rings, whose line is the message with this network ID. Nil: the
	// network's calls cannot be declined from here.
	RejectCall func(ctx context.Context, login *bridgev2.UserLogin, messageID networkid.MessageID) error
	// RemoveUnsent removes a message that was unsent with no line in its place.
	// Messenger and WhatsApp leave a line.
	RemoveUnsent bool
	// Encrypted says that the chat is end-to-end encrypted, from its ID on the
	// network. Nil: the kind of thread that Messenger's sync gives; on a network
	// without such kinds no chat is.
	Encrypted func(chat networkid.PortalID) bool
}

// MessengerProfile is a further Messenger account beside the session's own:
// Messenger's behaviour, with its events tagged and no hold on the process.
func MessengerProfile(source string) *Profile {
	return &Profile{Source: source, SharedProcess: true, TakeMissed: true}
}

// messenger is the profile of the session's own Messenger account, the one an
// engine opened without a profile has.
func messenger() *Profile { return &Profile{TakeMissed: true} }

// chatsListed is Messenger's: the login has had both its backfills.
func chatsListed(login *database.UserLogin) bool {
	meta, ok := login.Metadata.(*metaid.UserLoginMetadata)
	return ok && meta.BackfillCompleted && meta.E2EEBackfillCompleted
}

// AccountError is an error after which nothing more may be sent, with the reason
// to record.
type AccountError struct {
	Err  error
	Code string
	// NotInLogs keeps the error from halting when it is only logged. The network
	// logs it for harmless things too, so only an error that an operation
	// returns counts.
	NotInLogs bool
}

// accountErrors are the errors after which nothing more may be sent to Meta.
var accountErrors = []AccountError{
	{Err: httpclient.ErrCheckpointRequired, Code: "checkpoint"},
	{Err: httpclient.ErrChallengeRequired, Code: "challenge"},
	{Err: httpclient.ErrConsentRequired, Code: "consent"},
	{Err: httpclient.ErrAccountSuspended, Code: "suspended"},
	{Err: httpclient.ErrTokenInvalidated, Code: "logged-out"},
	{Err: httpclient.ErrRateLimited, Code: "rate-limited"},
	{Err: whatsmeow.ErrIQRateOverLimit, Code: "rate-limited"},
}

func (e *Engine) accountErrors() []AccountError {
	if p := e.cfg.Profile; p.AccountErrors != nil {
		return p.AccountErrors
	}
	return accountErrors
}

// rejectedSend is Messenger's: a refusal of a message, from either side.
func rejectedSend(err error) bool {
	return errors.Is(err, connector.ErrServerRejectedMessage.InternalError) || errors.Is(err, whatsmeow.ErrServerReturnedError)
}

func (e *Engine) rejectedSend(err error) bool {
	if p := e.cfg.Profile; p.RejectedSend != nil {
		return p.RejectedSend(err)
	}
	return rejectedSend(err)
}

// stateHalt is Messenger's: what a connection state says about the account.
func stateHalt(evt localmatrix.Event) (code string, record, halt bool) {
	// The encrypted side's warnings are shown on whatever status the other side
	// has.
	encrypted := evt.Detail == string(connector.WAPermanentError) || evt.Detail == string(connector.WACATError)
	broken := evt.Status == string(status.StateBadCredentials) || evt.Status == string(status.StateUnknownError)
	switch {
	case !encrypted && !broken:
		return "", false, false
	case evt.Detail == string(connector.MetaConnectError) && isTransportFailure(evt.GoError):
		return evt.Detail, false, true
	default:
		return cmp.Or(evt.Detail, evt.Status), true, true
	}
}

func (e *Engine) stateHalt(evt localmatrix.Event) (code string, record, halt bool) {
	if p := e.cfg.Profile; p.StateHalt != nil {
		return p.StateHalt(evt)
	}
	return stateHalt(evt)
}

// DefaultStateHalt is Messenger's reading of a connection state, for a profile
// that changes only some of it.
func DefaultStateHalt(evt localmatrix.Event) (code string, record, halt bool) {
	return stateHalt(evt)
}

// IsTransportFailure tells a connect error that says nothing about the account.
func IsTransportFailure(goError string) bool { return isTransportFailure(goError) }

// isTransportFailure tells a connect error that says nothing about the account,
// such as being offline, from one that may.
func isTransportFailure(goError string) bool {
	return goError == "" ||
		// Our own stop.
		strings.Contains(goError, context.Canceled.Error()) ||
		strings.Contains(goError, httpclient.ErrRequestFailed.Error()) ||
		strings.Contains(goError, httpclient.ErrResponseReadFailed.Error()) ||
		strings.Contains(goError, httpclient.ErrUnexpectedError.Error()+" 5")
}

// stamped wraps a sink so that every event carries the profile's source.
func (p *Profile) stamped(sink func(localmatrix.Event)) func(localmatrix.Event) {
	if p.Source == "" {
		return sink
	}
	return func(evt localmatrix.Event) {
		evt.Network = p.Source
		sink(evt)
	}
}

// neverLeft says that creating a group failed before anything was sent.
func (e *Engine) neverLeft(err error) bool {
	if p := e.cfg.Profile; p.NeverLeft != nil {
		return p.NeverLeft(err)
	}
	return errors.Is(err, dgw.ErrSocketNotOpen) || errors.Is(err, messagix.ErrClientIsNil)
}
