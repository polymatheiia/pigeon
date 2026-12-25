// Package fakenet is a scripted network for tests. Nothing leaves the process.
package fakenet

import (
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"slices"
	"sync"
	"time"

	"github.com/rs/zerolog"
	"go.mau.fi/mautrix-meta/pkg/connector"
	"go.mau.fi/mautrix-meta/pkg/messagix/table"
	"go.mau.fi/mautrix-meta/pkg/metaid"
	"go.mau.fi/util/configupgrade"
	"go.mau.fi/util/ptr"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/bridgev2/simplevent"
	"maunium.net/go/mautrix/bridgev2/status"
	"maunium.net/go/mautrix/event"
)

const (
	loginID = networkid.UserLoginID("self")
	selfID  = networkid.UserID("self")
)

// Network is a bridgev2.NetworkConnector that records what the engine asks of
// it. It survives an engine restart, so tests can see what was repeated.
type Network struct {
	logouts   int   // guarded by mu
	logoutErr error // guarded by mu
	strayErr  error // guarded by mu

	mu           sync.Mutex
	br           *bridgev2.Bridge
	failSends    bool
	timeoutSends bool
	sent         []string
	startErr     error
	receipts     []string
	implicit     []string
	accepted     []string
	deleted      []string
	requestErr   error
	fetches      map[string]int
	fetchTimes   []time.Time
	ended        map[string]bool
	held         map[string]chan struct{}
	connects     int
	sendErr      error
	answerDelay  time.Duration
	fetchErr     error
	onConnect    *status.BridgeState
	login        loginScript
	hang         chan struct{}
	hangErr      error
	cancelled    int
	attempts     int
	files        []SentFile
	heldSends    chan struct{}
	onCaps       func()
	chats        chats
	variant      Variant

	avatars       map[string][]byte
	silent        map[string]bool
	avatarErr     error
	avatarFetches int
	acts          actions

	onReadState func(context.Context, *bridgev2.Portal, connector.ThreadReadState)
	onKeyChange func(ctx context.Context, chat networkid.PortalKey, own bool, at time.Time)
}

// SetOnThreadReadState is what the patched mautrix-meta has.
func (n *Network) SetOnThreadReadState(tell func(context.Context, *bridgev2.Portal, connector.ThreadReadState)) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.onReadState = tell
}

// ListChat lists a chat without its messages and says how far the owner has read
// it, as a first login does.
func (n *Network) ListChat(chatID string, state connector.ThreadReadState) {
	n.mu.Lock()
	tell := n.onReadState
	n.mu.Unlock()
	br := n.bridge()
	br.QueueRemoteEvent(br.GetCachedUserLoginByID(loginID), &simplevent.ChatResync{
		EventMeta: simplevent.EventMeta{
			Type:           bridgev2.RemoteEventChatResync,
			PortalKey:      networkid.PortalKey{ID: networkid.PortalID(chatID), Receiver: loginID},
			CreatePortal:   true,
			PostHandleFunc: func(ctx context.Context, portal *bridgev2.Portal) { tell(ctx, portal, state) },
		},
		ChatInfo: &bridgev2.ChatInfo{Name: &chatID, Members: &bridgev2.ChatMemberList{}, CanBackfill: true},
	})
}

// SetOnKeyChange is what the patched mautrix-meta has.
func (n *Network) SetOnKeyChange(tell func(ctx context.Context, chat networkid.PortalKey, own bool, at time.Time)) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.onKeyChange = tell
}

// ChangeKey says that the encryption key of the person in a chat changed, or of
// one of the owner's own devices.
func (n *Network) ChangeKey(chatID string, own bool, at time.Time) {
	n.mu.Lock()
	tell := n.onKeyChange
	n.mu.Unlock()
	if tell != nil {
		tell(context.Background(), networkid.PortalKey{ID: networkid.PortalID(chatID), Receiver: loginID}, own, at)
	}
}

// SentFile is a file as it reached the network.
type SentFile struct {
	MsgType          event.MessageType
	Name, Body, MIME string
	// mautrix-meta tells a voice message by the first in ordinary chats and by
	// the second in encrypted ones.
	Voice, EncryptedVoice bool
	Width, Height         int
	DurationMS            int
	Data                  []byte
}

var _ bridgev2.NetworkConnector = (*Network)(nil)
var _ bridgev2.ReadReceiptHandlingNetworkAPI = (*client)(nil)
var _ bridgev2.BackfillingNetworkAPI = (*client)(nil)
var _ bridgev2.MessageRequestAcceptingNetworkAPI = (*client)(nil)
var _ bridgev2.DeleteChatHandlingNetworkAPI = (*client)(nil)

// Variant makes the fake answer as another Meta network does. The zero value is
// Messenger.
type Variant struct {
	NetworkID, Display string
	// General is what the network can do as a whole. Nil: as Messenger.
	General func() *bridgev2.NetworkGeneralCapabilities
	// Capabilities is what a chat takes. Nil: as Messenger's library.
	Capabilities func(ctx context.Context, portal *bridgev2.Portal) *event.RoomFeatures
	// Init runs the library's own start-up, which builds its lists of what a chat
	// takes. Nil: Messenger's.
	Init func(br *bridgev2.Bridge)
	// Flow is the login flow's ID. Empty: "messenger".
	Flow string
	// Cookies are the cookie names the login asks for, all required, with the
	// domain they live on. Empty: Messenger's two.
	Cookies      []string
	CookieDomain string
	// NoHistoryStep ends the login once the cookies are in: the network has no
	// encrypted history to restore.
	NoHistoryStep bool
	// NoUserAgent leaves the cookie step without a user agent, as Instagram's
	// connector does.
	NoUserAgent bool
	// DirectType is the thread type of a one-to-one chat the owner starts. Zero:
	// Messenger's encrypted one.
	DirectType table.ThreadType
}

// SetVariant makes the fake another network. Call it before the engine opens.
func (n *Network) SetVariant(v Variant) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.variant = v
}

func New() *Network {
	return &Network{fetches: map[string]int{}, ended: map[string]bool{}, held: map[string]chan struct{}{}}
}

// AddLogin logs the owner in without a login flow.
func (n *Network) AddLogin(ctx context.Context) error {
	user, err := n.bridge().GetUserByMXID(ctx, "@me:local")
	if err != nil {
		return err
	}
	_, err = user.NewLogin(ctx, &database.UserLogin{ID: loginID, RemoteName: "fake"}, nil)
	return err
}

// Deliver receives a message from someone else.
func (n *Network) Deliver(chatID, msgID, senderID, text string) {
	n.deliver(chatID, msgID, text, bridgev2.EventSender{Sender: networkid.UserID(senderID)})
}

// DeliverOwn receives a message the owner sent from another device.
func (n *Network) DeliverOwn(chatID, msgID, text string) {
	n.deliver(chatID, msgID, text, bridgev2.EventSender{IsFromMe: true, Sender: selfID, SenderLogin: loginID})
}

// DeliverAt is Deliver with the time the network stamped the message, which may be the same as another's.
func (n *Network) DeliverAt(chatID, msgID, senderID, text string, at time.Time, fromMe bool) {
	sender := bridgev2.EventSender{Sender: networkid.UserID(senderID)}
	if fromMe {
		sender = bridgev2.EventSender{IsFromMe: true, Sender: selfID, SenderLogin: loginID}
	}
	n.deliverAt(chatID, msgID, text, sender, at)
}

func (n *Network) deliver(chatID, msgID, text string, sender bridgev2.EventSender) {
	n.deliverAt(chatID, msgID, text, sender, time.Now())
}

func (n *Network) deliverAt(chatID, msgID, text string, sender bridgev2.EventSender, at time.Time) {
	br := n.bridge()
	br.QueueRemoteEvent(br.GetCachedUserLoginByID(loginID), &simplevent.Message[string]{
		EventMeta: simplevent.EventMeta{
			Type:         bridgev2.RemoteEventMessage,
			PortalKey:    networkid.PortalKey{ID: networkid.PortalID(chatID), Receiver: loginID},
			Sender:       sender,
			CreatePortal: true,
			Timestamp:    at,
		},
		ID:   networkid.MessageID(msgID),
		Data: text,
		ConvertMessageFunc: func(_ context.Context, _ *bridgev2.Portal, _ bridgev2.MatrixAPI, body string) (*bridgev2.ConvertedMessage, error) {
			return &bridgev2.ConvertedMessage{Parts: []*bridgev2.ConvertedMessagePart{{
				Type:    event.EventMessage,
				Content: &event.MessageEventContent{MsgType: event.MsgText, Body: body},
			}}}, nil
		},
	})
}

// DeliverPart receives a message from someone else that the network's own
// converter made: a part with its content and extra fields.
func (n *Network) DeliverPart(chatID, msgID, senderID string, part *bridgev2.ConvertedMessagePart) {
	n.DeliverConverted(chatID, msgID, senderID, func(context.Context, *bridgev2.Portal) (*bridgev2.ConvertedMessagePart, error) {
		return part, nil
	})
}

// DeliverConverted is DeliverPart for a part that needs the bridge to make it,
// as a file does to name its URI.
func (n *Network) DeliverConverted(chatID, msgID, senderID string, convert func(context.Context, *bridgev2.Portal) (*bridgev2.ConvertedMessagePart, error)) {
	br := n.bridge()
	br.QueueRemoteEvent(br.GetCachedUserLoginByID(loginID), &simplevent.Message[string]{
		EventMeta: simplevent.EventMeta{
			Type:         bridgev2.RemoteEventMessage,
			PortalKey:    networkid.PortalKey{ID: networkid.PortalID(chatID), Receiver: loginID},
			Sender:       bridgev2.EventSender{Sender: networkid.UserID(senderID)},
			CreatePortal: true,
			Timestamp:    time.Now(),
		},
		ID: networkid.MessageID(msgID),
		ConvertMessageFunc: func(ctx context.Context, portal *bridgev2.Portal, _ bridgev2.MatrixAPI, _ string) (*bridgev2.ConvertedMessage, error) {
			part, err := convert(ctx, portal)
			if err != nil {
				return nil, err
			}
			return &bridgev2.ConvertedMessage{Parts: []*bridgev2.ConvertedMessagePart{part}}, nil
		},
	})
}

// DeliverDecrypted replaces a received message's notice with its content, as a
// message that was decrypted late arrives: an edit of the stored part.
func (n *Network) DeliverDecrypted(chatID, msgID, senderID string, content *bridgev2.ConvertedMessagePart) {
	br := n.bridge()
	br.QueueRemoteEvent(br.GetCachedUserLoginByID(loginID), &simplevent.Message[string]{
		EventMeta: simplevent.EventMeta{
			Type:      bridgev2.RemoteEventEdit,
			PortalKey: networkid.PortalKey{ID: networkid.PortalID(chatID), Receiver: loginID},
			Sender:    bridgev2.EventSender{Sender: networkid.UserID(senderID)},
			Timestamp: time.Now(),
		},
		TargetMessage: networkid.MessageID(msgID),
		ConvertEditFunc: func(_ context.Context, _ *bridgev2.Portal, _ bridgev2.MatrixAPI, existing []*database.Message, _ string) (*bridgev2.ConvertedEdit, error) {
			return &bridgev2.ConvertedEdit{ModifiedParts: []*bridgev2.ConvertedEditPart{content.ToEditPart(existing[0])}}, nil
		},
	})
}

// DeliverEmptyChat adds a chat of the given type with no message in it.
func (n *Network) DeliverEmptyChat(chatID string, threadType table.ThreadType) {
	br := n.bridge()
	name := chatID
	br.QueueRemoteEvent(br.GetCachedUserLoginByID(loginID), &simplevent.ChatResync{
		EventMeta: simplevent.EventMeta{
			Type:         bridgev2.RemoteEventChatResync,
			PortalKey:    networkid.PortalKey{ID: networkid.PortalID(chatID), Receiver: loginID},
			CreatePortal: true,
		},
		ChatInfo: &bridgev2.ChatInfo{
			Name: &name,
			// Without members the bridge asks GetChatInfo instead.
			Members:     &bridgev2.ChatMemberList{},
			CanBackfill: true,
			ExtraUpdates: func(_ context.Context, portal *bridgev2.Portal) bool {
				portal.Metadata.(*metaid.PortalMetadata).ThreadType = threadType
				return true
			},
		},
	})
}

// ChatSpec is what the network says about a chat.
type ChatSpec struct {
	Direct, Request bool
	MutedUntil      time.Time // zero says nothing
	// Peer is the other person of a direct chat, who has a picture if SetAvatar gave one.
	Peer string
}

// AddChat announces a chat. Calling it again updates the chat.
func (n *Network) AddChat(chatID string, spec ChatSpec) {
	br := n.bridge()
	name := chatID
	info := &bridgev2.ChatInfo{
		Name: &name,
		// Without members the bridge asks GetChatInfo instead.
		Members:        &bridgev2.ChatMemberList{},
		MessageRequest: &spec.Request,
		CanBackfill:    true,
	}
	if spec.Direct {
		info.Type = ptr.Ptr(database.RoomTypeDM)
		if spec.Peer != "" {
			info.Members.OtherUserID = networkid.UserID(spec.Peer)
		}
	}
	if !spec.MutedUntil.IsZero() {
		info.UserLocal = &bridgev2.UserLocalPortalInfo{MutedUntil: &spec.MutedUntil}
	}
	br.QueueRemoteEvent(br.GetCachedUserLoginByID(loginID), &simplevent.ChatResync{
		EventMeta: simplevent.EventMeta{
			Type:         bridgev2.RemoteEventChatResync,
			PortalKey:    networkid.PortalKey{ID: networkid.PortalID(chatID), Receiver: loginID},
			CreatePortal: true,
		},
		ChatInfo: info,
	})
}

// Missed is what the network hands over with a chat's update after the phone was
// away: the messages it missed, and whether the owner has read them elsewhere.
type Missed struct {
	Messages []*bridgev2.BackfillMessage
	Read     bool
}

// DeliverMissed updates a chat with one message that came while the phone was
// away, as mautrix-meta does for a chat that is not encrypted.
func (n *Network) DeliverMissed(chatID, msgID, senderID, text string, read bool) {
	br := n.bridge()
	now := time.Now()
	br.QueueRemoteEvent(br.GetCachedUserLoginByID(loginID), &simplevent.ChatResync{
		EventMeta: simplevent.EventMeta{
			Type:         bridgev2.RemoteEventChatResync,
			PortalKey:    networkid.PortalKey{ID: networkid.PortalID(chatID), Receiver: loginID},
			CreatePortal: true,
		},
		LatestMessageTS: now,
		BundledBackfillData: &Missed{Read: read, Messages: []*bridgev2.BackfillMessage{{
			ConvertedMessage: &bridgev2.ConvertedMessage{Parts: []*bridgev2.ConvertedMessagePart{{
				Type:    event.EventMessage,
				Content: &event.MessageEventContent{MsgType: event.MsgText, Body: text},
			}}},
			Sender:    bridgev2.EventSender{Sender: networkid.UserID(senderID)},
			ID:        networkid.MessageID(msgID),
			Timestamp: now,
		}}},
	})
}

// DeliverReadReceipt is the owner reading up to a message on another device.
func (n *Network) DeliverReadReceipt(chatID, msgID string) {
	br := n.bridge()
	br.QueueRemoteEvent(br.GetCachedUserLoginByID(loginID), &simplevent.Receipt{
		EventMeta: simplevent.EventMeta{
			Type:      bridgev2.RemoteEventReadReceipt,
			PortalKey: networkid.PortalKey{ID: networkid.PortalID(chatID), Receiver: loginID},
			Sender:    bridgev2.EventSender{IsFromMe: true, Sender: selfID, SenderLogin: loginID},
		},
		LastTarget: networkid.MessageID(msgID),
	})
}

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

func (n *Network) bridge() *bridgev2.Bridge {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.br
}

func (n *Network) Init(br *bridgev2.Bridge) {
	n.mu.Lock()
	initLibrary := n.variant.Init
	n.mu.Unlock()
	// Only the library's own start-up builds its lists of what a chat takes.
	if initLibrary != nil {
		initLibrary(br)
	} else {
		new(connector.MetaConnector).Init(br)
	}
	n.mu.Lock()
	defer n.mu.Unlock()
	n.br = br
}

func (n *Network) Start(context.Context) error {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.startErr
}

// FailStart makes every start of a bridge fail with err. Nil ends that.
func (n *Network) FailStart(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.startErr = err
}

func (n *Network) GetName() bridgev2.BridgeName {
	n.mu.Lock()
	defer n.mu.Unlock()
	if v := n.variant; v.NetworkID != "" {
		return bridgev2.BridgeName{DisplayName: v.Display, NetworkID: v.NetworkID, BeeperBridgeType: v.NetworkID}
	}
	return bridgev2.BridgeName{DisplayName: "Fake", NetworkID: "fake", BeeperBridgeType: "fake"}
}

func (n *Network) GetDBMetaTypes() database.MetaTypes {
	return database.MetaTypes{
		Portal:    func() any { return &metaid.PortalMetadata{} },
		UserLogin: func() any { return &metaid.UserLoginMetadata{} },
	}
}

func (n *Network) GetCapabilities() *bridgev2.NetworkGeneralCapabilities {
	n.mu.Lock()
	general := n.variant.General
	n.mu.Unlock()
	if general != nil {
		return general()
	}
	// As mautrix-meta does.
	return &bridgev2.NetworkGeneralCapabilities{ImplicitReadReceipts: true}
}

func (n *Network) GetConfig() (string, any, configupgrade.Upgrader) { return "", nil, nil }
func (n *Network) GetBridgeInfoVersion() (int, int)                 { return 1, 1 }
func (n *Network) GetLoginFlows() []bridgev2.LoginFlow              { return nil }

func (n *Network) LoadUserLogin(_ context.Context, login *bridgev2.UserLogin) error {
	login.Client = &client{n: n, login: login}
	return nil
}

type client struct {
	n     *Network
	login *bridgev2.UserLogin
}

func (c *client) Connect(ctx context.Context) {
	c.n.mu.Lock()
	c.n.connects++
	state, hang, hangErr := c.n.onConnect, c.n.hang, c.n.hangErr
	c.n.mu.Unlock()
	if hang != nil {
		if hangErr != nil {
			c.login.Log.Error().Err(hangErr).Msg("Failed to connect")
		}
		select {
		case <-hang:
		case <-ctx.Done():
			c.n.mu.Lock()
			c.n.cancelled++
			c.n.mu.Unlock()
		}
		return
	}
	if state != nil {
		c.login.BridgeState.Send(*state)
	}
}

func (c *client) Disconnect()      {}
func (c *client) IsLoggedIn() bool { return true }
func (c *client) LogoutRemote(ctx context.Context) {
	c.n.mu.Lock()
	c.n.logouts++
	err, stray := c.n.logoutErr, c.n.strayErr
	c.n.mu.Unlock()
	if stray != nil {
		c.login.Log.Err(stray).Msg("Failed to do something else")
	}
	if err != nil {
		zerolog.Ctx(ctx).Err(err).Msg("Failed to log out")
	}
	// The network ends the connection, which looks like any other ended login.
	c.login.BridgeState.Send(status.BridgeState{StateEvent: status.StateBadCredentials, Error: "fake-logged-out"})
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

func (c *client) IsThisUser(_ context.Context, userID networkid.UserID) bool {
	return userID == selfID
}

func (c *client) GetChatInfo(_ context.Context, portal *bridgev2.Portal) (*bridgev2.ChatInfo, error) {
	name := string(portal.ID)
	return &bridgev2.ChatInfo{Name: &name, CanBackfill: true}, nil
}

// GetUserInfo asks only about people without a name, as mautrix-meta does.
func (c *client) GetUserInfo(_ context.Context, ghost *bridgev2.Ghost) (*bridgev2.UserInfo, error) {
	if c.n.silentAbout(string(ghost.ID)) {
		return nil, nil
	}
	if avatar, ok := c.n.avatar(string(ghost.ID)); ok {
		info := &bridgev2.UserInfo{Avatar: avatar}
		if ghost.Name == "" {
			name := string(ghost.ID)
			info.Name = &name
		}
		return info, nil
	}
	if ghost.Name != "" {
		return nil, nil
	}
	c.n.mu.Lock()
	c.n.chats.lookups = append(c.n.chats.lookups, string(ghost.ID))
	c.n.mu.Unlock()
	name := string(ghost.ID)
	return &bridgev2.UserInfo{Name: &name}, nil
}

// GetCapabilities answers as mautrix-meta does, so the library applies its real
// limits.
func (c *client) GetCapabilities(ctx context.Context, portal *bridgev2.Portal) *event.RoomFeatures {
	c.n.mu.Lock()
	hook, caps := c.n.onCaps, c.n.variant.Capabilities
	c.n.mu.Unlock()
	if hook != nil {
		hook()
	}
	if caps != nil {
		return caps(ctx, portal)
	}
	return new(connector.MetaClient).GetCapabilities(ctx, portal)
}

func (c *client) HandleMatrixMessage(ctx context.Context, msg *bridgev2.MatrixMessage) (*bridgev2.MatrixMessageResponse, error) {
	c.n.mu.Lock()
	c.n.attempts++
	held, sendErr, delay := c.n.heldSends, c.n.sendErr, c.n.answerDelay
	c.n.mu.Unlock()
	if held != nil {
		<-held
	}
	if sendErr != nil && delay > 0 {
		zerolog.Ctx(ctx).Err(sendErr).Msg("Fake send failure")
		time.Sleep(delay)
	}
	file, err := c.readFile(ctx, msg)
	if err != nil {
		return nil, fmt.Errorf("%w: %w", bridgev2.ErrMediaDownloadFailed, err)
	}
	c.n.mu.Lock()
	defer c.n.mu.Unlock()
	if c.n.sendErr != nil {
		return nil, bridgev2.WrapErrorInStatus(c.n.sendErr).WithIsCertain(true)
	} else if c.n.failSends {
		return nil, bridgev2.WrapErrorInStatus(errors.New("fake send failure")).
			WithStatus(event.MessageStatusFail).WithIsCertain(true)
	} else if c.n.timeoutSends {
		return nil, bridgev2.WrapErrorInStatus(context.DeadlineExceeded).WithIsCertain(false)
	}
	c.n.sent = append(c.n.sent, msg.Content.Body)
	networkID := networkid.MessageID(rand.Text())
	c.n.acts.sentIDs = append(c.n.acts.sentIDs, string(networkID))
	if msg.ReplyTo != nil {
		c.n.acts.log = append(c.n.acts.log, Action{Kind: "reply", Chat: string(msg.Portal.ID), Target: string(msg.ReplyTo.ID), Text: msg.Content.Body})
	}
	if file != nil {
		c.n.files = append(c.n.files, *file)
	}
	return &bridgev2.MatrixMessageResponse{
		DB: &database.Message{ID: networkID, SenderID: selfID},
	}, nil
}

// readFile reads a message's file the way mautrix-meta does before uploading it.
// It returns nil for a message without one.
func (c *client) readFile(ctx context.Context, msg *bridgev2.MatrixMessage) (*SentFile, error) {
	content := msg.Content
	if content.URL == "" {
		return nil, nil
	}
	data, err := c.login.Bridge.Bot.DownloadMedia(ctx, content.URL, content.File)
	if err != nil {
		return nil, err
	}
	_, encryptedVoice := msg.Event.Content.Raw["org.matrix.msc3245.voice"]
	file := &SentFile{MsgType: content.MsgType, Name: content.FileName, Body: content.Body,
		Voice: content.MSC3245Voice != nil, EncryptedVoice: encryptedVoice, Data: data}
	if content.Info != nil {
		file.MIME = content.Info.MimeType
		file.Width, file.Height, file.DurationMS = content.Info.Width, content.Info.Height, content.Info.Duration
	}
	return file, nil
}

func (c *client) HandleMatrixReadReceipt(ctx context.Context, msg *bridgev2.MatrixReadReceipt) error {
	if msg.Implicit {
		return c.handleImplicitReceipt(ctx, msg)
	}
	c.n.mu.Lock()
	defer c.n.mu.Unlock()
	if msg.ExactMessage != nil {
		c.n.receipts = append(c.n.receipts, string(msg.ExactMessage.ID))
	}
	return nil
}

// handleImplicitReceipt picks the messages that mautrix-meta would mark: on
// encrypted chats it sends a receipt for implicit ones too.
func (c *client) handleImplicitReceipt(ctx context.Context, msg *bridgev2.MatrixReadReceipt) error {
	if !msg.ReadUpTo.After(msg.LastRead) {
		return nil
	}
	after := msg.LastRead
	if after.IsZero() {
		after = msg.ReadUpTo.Add(-5 * time.Second)
	}
	messages, err := msg.Portal.Bridge.DB.Message.GetMessagesBetweenTimeQuery(ctx, msg.Portal.PortalKey, after, msg.ReadUpTo)
	if err != nil {
		return err
	}
	c.n.mu.Lock()
	defer c.n.mu.Unlock()
	for _, m := range messages {
		if m.SenderID != selfID {
			c.n.implicit = append(c.n.implicit, string(m.ID))
		}
	}
	return nil
}

func (c *client) HandleMatrixAcceptMessageRequest(_ context.Context, msg *bridgev2.MatrixAcceptMessageRequest) error {
	c.n.mu.Lock()
	defer c.n.mu.Unlock()
	if c.n.requestErr != nil {
		return c.n.requestErr
	}
	c.n.accepted = append(c.n.accepted, string(msg.Portal.ID))
	return nil
}

func (c *client) HandleMatrixDeleteChat(_ context.Context, msg *bridgev2.MatrixDeleteChat) error {
	c.n.mu.Lock()
	defer c.n.mu.Unlock()
	if c.n.requestErr != nil {
		return c.n.requestErr
	}
	c.n.deleted = append(c.n.deleted, string(msg.Portal.ID))
	return nil
}

// FetchMessages returns two messages older than the oldest one known.
func (c *client) FetchMessages(_ context.Context, params bridgev2.FetchMessagesParams) (*bridgev2.FetchMessagesResponse, error) {
	chatID := string(params.Portal.ID)
	// What came with the chat's update needs no request.
	if missed, ok := params.BundledData.(*Missed); ok && params.Forward {
		return &bridgev2.FetchMessagesResponse{Messages: missed.Messages, MarkRead: missed.Read}, nil
	}
	// Without it mautrix-meta asks only for an encrypted chat.
	if meta, ok := params.Portal.Metadata.(*metaid.PortalMetadata); ok && params.Forward && !meta.ThreadType.IsWhatsApp() {
		return nil, nil
	}
	c.n.mu.Lock()
	c.n.fetches[chatID]++
	page := c.n.fetches[chatID]
	c.n.fetchTimes = append(c.n.fetchTimes, time.Now())
	ended, held, fetchErr := c.n.ended[chatID], c.n.held[chatID], c.n.fetchErr
	c.n.mu.Unlock()
	if held != nil {
		<-held
	}
	if fetchErr != nil {
		return nil, fetchErr
	}
	before := time.Now()
	if params.AnchorMessage != nil {
		before = params.AnchorMessage.Timestamp
	}
	resp := &bridgev2.FetchMessagesResponse{HasMore: !ended}
	for i := 2; i >= 1; i-- {
		resp.Messages = append(resp.Messages, &bridgev2.BackfillMessage{
			ConvertedMessage: &bridgev2.ConvertedMessage{Parts: []*bridgev2.ConvertedMessagePart{{
				Type:    event.EventMessage,
				Content: &event.MessageEventContent{MsgType: event.MsgText, Body: fmt.Sprintf("old %d.%d", page, i)},
			}}},
			Sender:    bridgev2.EventSender{Sender: "bob"},
			ID:        networkid.MessageID(fmt.Sprintf("%s-%d-%d", chatID, page, i)),
			Timestamp: before.Add(-time.Duration(i) * time.Second),
		})
	}
	return resp, nil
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
