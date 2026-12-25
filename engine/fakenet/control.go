package fakenet

import (
	"context"
	"slices"
	"sync"
	"time"

	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/bridgev2/simplevent"
	"maunium.net/go/mautrix/bridgev2/status"
)

// HoldSends keeps messages from leaving until release is called.
func (n *Network) HoldSends() (release func()) {
	n.mu.Lock()
	defer n.mu.Unlock()
	held := make(chan struct{})
	n.heldSends = held
	return sync.OnceFunc(func() { close(held) })
}

// Attempts returns how many messages the engine tried to send.
func (n *Network) Attempts() int {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.attempts
}

// Files returns the files that reached the network.
func (n *Network) Files() []SentFile {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.files)
}

// OnCapabilities runs f each time the engine or the library asks what a chat
// takes. The engine does that between checking a chat and copying a file to it.
func (n *Network) OnCapabilities(f func()) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.onCaps = f
}

// FailRequests makes accepting and deleting fail with a given error.
func (n *Network) FailRequests(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.requestErr = err
}

// Accepted returns the chats whose message request was accepted.
func (n *Network) Accepted() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.accepted)
}

// Deleted returns the chats deleted on the network.
func (n *Network) Deleted() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.deleted)
}

// ImplicitReceipts returns the incoming messages that doing something else in a
// chat marked as read.
func (n *Network) ImplicitReceipts() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.implicit)
}

// FailSends makes sends fail for certain: the message did not leave.
func (n *Network) FailSends(fail bool) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.failSends = fail
}

// TimeoutSends makes sends end without knowing whether the message arrived.
func (n *Network) TimeoutSends(timeout bool) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.timeoutSends = timeout
}

// FailSendsWith makes sends fail with a given error.
func (n *Network) FailSendsWith(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.sendErr = err
}

// AnswerSlowly makes a failing send log its error, as the networks do, and
// answer only after a delay.
func (n *Network) AnswerSlowly(delay time.Duration) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.answerDelay = delay
}

// FailFetches makes history requests fail with a given error.
func (n *Network) FailFetches(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.fetchErr = err
}

// SetStateOnConnect reports a state each time the login connects.
func (n *Network) SetStateOnConnect(state status.BridgeState) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.onConnect = &state
}

// HangOnConnect makes each later connect log an error, if not nil, and then
// stay until its context is cancelled or release is called, as a network that
// keeps retrying does.
func (n *Network) HangOnConnect(logged error) (release func()) {
	n.mu.Lock()
	defer n.mu.Unlock()
	hang := make(chan struct{})
	n.hang, n.hangErr = hang, logged
	return sync.OnceFunc(func() { close(hang) })
}

// CancelledConnects returns how many hanging connects were cancelled.
func (n *Network) CancelledConnects() int {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.cancelled
}

// Connects returns how many times the engine connected the login.
func (n *Network) Connects() int {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.connects
}

// EndHistory makes the next page of a chat its last one.
func (n *Network) EndHistory(chatID string) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.ended[chatID] = true
}

// HoldFetches keeps history requests for a chat open until release is called.
func (n *Network) HoldFetches(chatID string) (release func()) {
	n.mu.Lock()
	defer n.mu.Unlock()
	held := make(chan struct{})
	n.held[chatID] = held
	return sync.OnceFunc(func() { close(held) })
}

// FetchCount returns how many history requests were made for a chat.
func (n *Network) FetchCount(chatID string) int {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.fetches[chatID]
}

// FetchTimes returns when each history request arrived.
func (n *Network) FetchTimes() []time.Time {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.fetchTimes)
}

// SetState reports a connection state for the login.
func (n *Network) SetState(state status.BridgeState) {
	n.bridge().GetCachedUserLoginByID(loginID).BridgeState.Send(state)
}

// Sent returns the texts that reached the network.
func (n *Network) Sent() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.sent)
}

// ReadReceipts returns the IDs of the messages marked as read.
func (n *Network) ReadReceipts() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.receipts)
}

// FailStart makes every start of a bridge fail with err. Nil ends that.
func (n *Network) FailStart(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.startErr = err
}

// Logouts returns how often the session was ended on the network.
func (n *Network) Logouts() int {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.logouts
}

// FailLogouts makes ending the session fail, which is only logged.
func (n *Network) FailLogouts(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.logoutErr = err
}

// FailElsewhereDuringLogout logs an error that is not about ending the session
// while it is ended.
func (n *Network) FailElsewhereDuringLogout(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.strayErr = err
}

// DeleteElsewhere is the owner deleting a chat on another device.
func (n *Network) DeleteElsewhere(chatID string) {
	br := n.bridge()
	br.QueueRemoteEvent(br.GetCachedUserLoginByID(loginID), &simplevent.ChatDelete{
		EventMeta: simplevent.EventMeta{
			Type:      bridgev2.RemoteEventChatDelete,
			PortalKey: networkid.PortalKey{ID: networkid.PortalID(chatID), Receiver: loginID},
		},
	})
}

// SetAvatar gives a person a profile picture. The network only sends it when
// the picture is asked for: AvatarFetches counts those.
func (n *Network) SetAvatar(userID string, data []byte) {
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.avatars == nil {
		n.avatars = map[string][]byte{}
	}
	n.avatars[userID] = data
}

// SilenceUserInfo makes the network answer nothing at all about a person, as
// mautrix-meta does for one that already has a name: the picture is not given
// here even if there is one. False undoes it.
func (n *Network) SilenceUserInfo(userID string, silent bool) {
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.silent == nil {
		n.silent = map[string]bool{}
	}
	n.silent[userID] = silent
}

func (n *Network) silentAbout(userID string) bool {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.silent[userID]
}

// FailAvatars makes asking for a picture fail with err, until it is called with nil.
func (n *Network) FailAvatars(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.avatarErr = err
}

// AvatarFetches is how many times a picture was downloaded.
func (n *Network) AvatarFetches() int {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.avatarFetches
}

func (n *Network) avatar(userID string) (*bridgev2.Avatar, bool) {
	n.mu.Lock()
	defer n.mu.Unlock()
	data, ok := n.avatars[userID]
	if !ok {
		return nil, false
	}
	return &bridgev2.Avatar{
		ID: networkid.AvatarID(userID),
		Get: func(context.Context) ([]byte, error) {
			n.mu.Lock()
			defer n.mu.Unlock()
			n.avatarFetches++
			return data, n.avatarErr
		},
	}, true
}
