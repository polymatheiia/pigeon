// Package fakenet is a scripted network for tests. Nothing leaves the process.
package fakenet

import (
	"context"
	"sync"
	"time"

	"go.mau.fi/mautrix-meta/pkg/connector"
	"go.mau.fi/mautrix-meta/pkg/messagix/table"
	"go.mau.fi/mautrix-meta/pkg/metaid"
	"go.mau.fi/util/configupgrade"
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
