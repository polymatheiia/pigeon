// Package fakewa is a scripted WhatsApp network for tests. Nothing leaves the
// process. It is modelled on fakenet, with the metadata types, the login flow
// and the capabilities of the real connector. Each engine takes a Network of
// its own: two accounts are two New() values.
package fakewa

import (
	"bytes"
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"io"
	"slices"
	"sort"
	"strings"
	"sync"
	"time"

	"go.mau.fi/mautrix-whatsapp/pkg/connector"
	"go.mau.fi/mautrix-whatsapp/pkg/waid"
	"go.mau.fi/util/configupgrade"
	"go.mau.fi/util/ptr"
	"go.mau.fi/whatsmeow/types"
	"maunium.net/go/mautrix"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/bridgev2/simplevent"
	"maunium.net/go/mautrix/bridgev2/status"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"
	"maunium.net/go/mautrix/mediaproxy"
)

const (
	// selfID is the owner as a sender.
	selfID = networkid.UserID("self")
	// phone is the number the fake account is linked as.
	phone = "15550100001"
)

var loginID = waid.MakeUserLoginID(types.NewJID(phone, types.DefaultUserServer))

// Network is a bridgev2.NetworkConnector that records what the engine asks of
// it.
type Network struct {
	mu           sync.Mutex
	br           *bridgev2.Bridge
	failSends    bool
	timeoutSends bool
	sendErr      error
	heldSends    chan struct{}
	attempts     int
	sent         []string
	files        []SentFile
	receipts     []string
	connects     int
	fetches      map[string]int
	ended        map[string]bool
	pages        map[string][][]string
	seeded       map[string][]string
	served       map[string][]byte
	downloads    []string
	contacts     map[string]string
	ownerWrote   map[string]bool
	lookups      []string
	resolveErr   error
	groups       []string
	members      [][]string
	groupErr     error
	renames      []string
	pairing      pairing
}

// SentFile is a file as it reached the network.
type SentFile struct {
	MsgType          event.MessageType
	Name, Body, MIME string
	Voice            bool
	Width, Height    int
	DurationMS       int
	Data             []byte
}

// Media is a file that arrives. Ref is the network's ID of it, which the
// engine keeps to ask for the file later.
type Media struct {
	Kind, Name, MIME string // Kind: photo, video, voice, audio, file or sticker
	Size             int64
	Ref              []byte
	// After makes the message disappear this long after it arrives. Zero: never.
	After time.Duration
}

// ChatSpec is what the network says about a chat.
type ChatSpec struct {
	Direct     bool
	MutedUntil time.Time // zero says nothing
}

var (
	_ bridgev2.NetworkConnector              = (*Network)(nil)
	_ bridgev2.ReadReceiptHandlingNetworkAPI = (*client)(nil)
	_ bridgev2.BackfillingNetworkAPI         = (*client)(nil)
	_ bridgev2.UserSearchingNetworkAPI       = (*client)(nil)
	_ bridgev2.IdentifierResolvingNetworkAPI = (*client)(nil)
	_ bridgev2.GroupCreatingNetworkAPI       = (*client)(nil)
	_ bridgev2.RoomNameHandlingNetworkAPI    = (*client)(nil)
)

func New() *Network {
	n := &Network{
		fetches: map[string]int{}, ended: map[string]bool{}, pages: map[string][][]string{}, seeded: map[string][]string{}, served: map[string][]byte{},
		contacts: map[string]string{}, ownerWrote: map[string]bool{},
	}
	n.resetPairing()
	return n
}

// AddLogin links the account without the flow.
func (n *Network) AddLogin(ctx context.Context) error {
	user, err := n.bridge().GetUserByMXID(ctx, "@me:local")
	if err != nil {
		return err
	}
	_, err = user.NewLogin(ctx, newLogin(), nil)
	return err
}

func newLogin() *database.UserLogin {
	return &database.UserLogin{
		ID:         loginID,
		RemoteName: "+" + phone,
		Metadata:   &waid.UserLoginMetadata{WADeviceID: 1},
	}
}

func (n *Network) key(chatID string) networkid.PortalKey {
	return networkid.PortalKey{ID: networkid.PortalID(chatID), Receiver: loginID}
}

func (n *Network) queue(evt bridgev2.RemoteEvent) {
	br := n.bridge()
	br.QueueRemoteEvent(br.GetCachedUserLoginByID(loginID), evt)
}

// Deliver receives a message from someone else. A chat that does not exist is
// created.
func (n *Network) Deliver(chatID, msgID, senderID, text string) {
	n.deliver(chatID, msgID, bridgev2.EventSender{Sender: networkid.UserID(senderID)}, text, database.DisappearingSetting{}, nil)
}

// DeliverOwn receives a message the owner sent from another device.
func (n *Network) DeliverOwn(chatID, msgID, text string) {
	n.deliver(chatID, msgID, bridgev2.EventSender{IsFromMe: true, Sender: selfID, SenderLogin: loginID}, text, database.DisappearingSetting{}, nil)
}

// DeliverDisappearing receives a message that goes after the given time.
func (n *Network) DeliverDisappearing(chatID, msgID, senderID, text string, after time.Duration) {
	n.deliver(chatID, msgID, bridgev2.EventSender{Sender: networkid.UserID(senderID)}, text, disappearAfter(after), nil)
}

// DeliverCall receives the line the real connector makes when a call comes in (video is "video" for a video call,
// "" for a voice call): the same words, with the same action mark.
func (n *Network) DeliverCall(chatID, msgID, senderID, callType string) {
	text := "Incoming call. Use the WhatsApp app to answer."
	if callType != "" {
		text = "Incoming " + callType + " call. Use the WhatsApp app to answer."
	}
	n.queue(&simplevent.Message[string]{
		EventMeta: simplevent.EventMeta{
			Type:         bridgev2.RemoteEventMessage,
			PortalKey:    n.key(chatID),
			Sender:       bridgev2.EventSender{Sender: networkid.UserID(senderID)},
			CreatePortal: true,
			Timestamp:    time.Now(),
		},
		ID:   networkid.MessageID(msgID),
		Data: callType,
		ConvertMessageFunc: func(_ context.Context, _ *bridgev2.Portal, _ bridgev2.MatrixAPI, callType string) (*bridgev2.ConvertedMessage, error) {
			return &bridgev2.ConvertedMessage{Parts: []*bridgev2.ConvertedMessagePart{{
				Type: event.EventMessage,
				Content: &event.MessageEventContent{
					MsgType: event.MsgText, Body: text,
					BeeperActionMessage: &event.BeeperActionMessage{
						Type: event.BeeperActionMessageCall, CallType: event.BeeperActionMessageCallType(callType),
					},
				},
				DBMetadata: &waid.MessageMetadata{},
			}}}, nil
		},
	})
}

func disappearAfter(after time.Duration) database.DisappearingSetting {
	if after == 0 {
		return database.DisappearingSetting{}
	}
	return database.DisappearingSetting{Type: event.DisappearingTypeAfterSend, Timer: after}
}

// DeliverMedia receives a file. The part's URL is the engine's media URI of
// m.Ref, as the real connector's direct media makes it.
func (n *Network) DeliverMedia(chatID, msgID, senderID string, m Media) {
	n.deliver(chatID, msgID, bridgev2.EventSender{Sender: networkid.UserID(senderID)}, "", disappearAfter(m.After), &m)
}

func (n *Network) deliver(chatID, msgID string, sender bridgev2.EventSender, text string, disappear database.DisappearingSetting, media *Media) {
	n.queue(&simplevent.Message[string]{
		EventMeta: simplevent.EventMeta{
			Type:         bridgev2.RemoteEventMessage,
			PortalKey:    n.key(chatID),
			Sender:       sender,
			CreatePortal: true,
			Timestamp:    time.Now(),
		},
		ID:   networkid.MessageID(msgID),
		Data: text,
		ConvertMessageFunc: func(ctx context.Context, portal *bridgev2.Portal, _ bridgev2.MatrixAPI, body string) (*bridgev2.ConvertedMessage, error) {
			content := &event.MessageEventContent{MsgType: event.MsgText, Body: body}
			eventType := event.EventMessage
			if media != nil {
				if media.Kind == "sticker" {
					eventType = event.EventSticker
				}
				uri, err := portal.Bridge.Matrix.GenerateContentURI(ctx, networkid.MediaID(media.Ref))
				if err != nil {
					return nil, err
				}
				content = fileContent(media, uri)
			}
			return &bridgev2.ConvertedMessage{
				Parts: []*bridgev2.ConvertedMessagePart{{
					Type: eventType, Content: content, DBMetadata: &waid.MessageMetadata{},
				}},
				Disappear: disappear,
			}, nil
		},
	})
}

func fileContent(m *Media, uri id.ContentURIString) *event.MessageEventContent {
	content := &event.MessageEventContent{
		MsgType:  event.MsgFile,
		Body:     m.Name,
		FileName: m.Name,
		URL:      uri,
		Info:     &event.FileInfo{MimeType: m.MIME, Size: int(m.Size)},
	}
	switch m.Kind {
	case "photo", "sticker":
		content.MsgType = event.MsgImage
	case "video":
		content.MsgType = event.MsgVideo
	case "voice":
		content.MsgType = event.MsgAudio
		content.MSC3245Voice = &event.MSC3245Voice{}
	case "audio":
		content.MsgType = event.MsgAudio
	}
	return content
}

// AddChat announces a chat. Calling it again updates the chat.
func (n *Network) AddChat(chatID string, spec ChatSpec) {
	name := chatID
	info := &bridgev2.ChatInfo{
		Name: &name,
		// Without members the bridge asks GetChatInfo instead.
		Members:     &bridgev2.ChatMemberList{},
		CanBackfill: true,
	}
	if spec.Direct {
		info.Type = ptr.Ptr(database.RoomTypeDM)
	}
	if !spec.MutedUntil.IsZero() {
		info.UserLocal = &bridgev2.UserLocalPortalInfo{MutedUntil: &spec.MutedUntil}
	}
	n.queue(&simplevent.ChatResync{
		EventMeta: simplevent.EventMeta{
			Type:         bridgev2.RemoteEventChatResync,
			PortalKey:    n.key(chatID),
			CreatePortal: true,
		},
		ChatInfo: info,
	})
}

// AddContact puts someone in the address book. An empty name removes them.
func (n *Network) AddContact(userID, name string) {
	n.mu.Lock()
	defer n.mu.Unlock()
	if name == "" {
		delete(n.contacts, userID)
	} else {
		n.contacts[userID] = name
	}
}

// SetOwnerWrote says whether the owner wrote in a chat's history.
func (n *Network) SetOwnerWrote(chatID string, wrote bool) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.ownerWrote[chatID] = wrote
}

// SetState reports a connection state for the login.
func (n *Network) SetState(state status.BridgeState) {
	n.bridge().GetCachedUserLoginByID(loginID).BridgeState.Send(state)
}

// LogError writes an error line to the engine's log, the way the connector logs
// the failures it only reports.
func (n *Network) LogError(err error, msg string) {
	n.bridge().Log.Error().Err(err).Msg(msg)
}

// HoldSends keeps messages from leaving until release is called.
func (n *Network) HoldSends() (release func()) {
	n.mu.Lock()
	defer n.mu.Unlock()
	held := make(chan struct{})
	n.heldSends = held
	return sync.OnceFunc(func() { close(held) })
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

// Sent returns the texts that reached the network.
func (n *Network) Sent() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.sent)
}

// Files returns the files that reached the network.
func (n *Network) Files() []SentFile {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.files)
}

// Attempts returns how many messages the engine tried to send.
func (n *Network) Attempts() int {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.attempts
}

// ReadReceipts returns the IDs of the messages marked as read.
func (n *Network) ReadReceipts() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.receipts)
}

// Connects returns how many times the engine connected the login.
func (n *Network) Connects() int {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.connects
}

// FetchCount returns how many history requests were made for a chat.
func (n *Network) FetchCount(chatID string) int {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.fetches[chatID]
}

// EndHistory makes the next page of a chat its last one.
func (n *Network) EndHistory(chatID string) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.ended[chatID] = true
}

// HistoryPages scripts the history of a chat: each page is the texts of its
// messages, oldest first, and the first page is the newest. A chat without
// pages gets two generated messages a page until EndHistory.
func (n *Network) HistoryPages(chatID string, pages ...[]string) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.pages[chatID] = pages
}

// SeedHistory stores the history that the phone handed over for a chat, oldest
// first, as the real connector keeps it in its tables. FetchMessages then serves
// it by the request's direction and anchor: the newest messages without an
// anchor, the ones before the anchor with one. No texts seeds a chat that has
// nothing yet. Seeded history replaces
// HistoryPages and the generated pages for that chat.
func (n *Network) SeedHistory(chatID string, texts ...string) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.seeded[chatID] = slices.Clone(texts)
	if texts == nil {
		n.seeded[chatID] = []string{}
	}
}

// Serve makes the network hand out data for a file reference.
func (n *Network) Serve(ref string, data []byte) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.served[ref] = data
}

// Downloads returns the references the engine asked for, in order.
func (n *Network) Downloads() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.downloads)
}

// Download is the network's file service, as the real connector's: it answers
// for a reference that Serve gave data for, and says the file is gone for any
// other, as WhatsApp does for a file it no longer keeps.
func (n *Network) Download(_ context.Context, mediaID networkid.MediaID, _ map[string]string) (mediaproxy.GetMediaResponse, error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.downloads = append(n.downloads, string(mediaID))
	data, ok := n.served[string(mediaID)]
	if !ok {
		return nil, mautrix.RespError{ErrCode: "COM.BEEPER.MEDIA_RELOAD_NEEDED", StatusCode: 404}
	}
	return &mediaproxy.GetMediaResponseData{
		Reader:        io.NopCloser(bytes.NewReader(data)),
		ContentLength: int64(len(data)),
	}, nil
}

// LookupCalls returns what the network was asked to look up: the numbers that
// were resolved to start a chat.
func (n *Network) LookupCalls() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.lookups)
}

// ResolveFails makes looking up a number fail with a given error. Nil ends it.
func (n *Network) ResolveFails(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.resolveErr = err
}

// GroupsCreated returns the names of the groups that were created.
func (n *Network) GroupsCreated() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.groups)
}

// Renames returns the names that the engine asked the network to give a chat.
func (n *Network) Renames() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.renames)
}

// GroupMembers returns the other members of each group that was created.
func (n *Network) GroupMembers() [][]string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.members)
}

// FailGroupCreate makes creating a group fail with a given error. Nil ends it.
func (n *Network) FailGroupCreate(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.groupErr = err
}

func (n *Network) bridge() *bridgev2.Bridge {
	n.mu.Lock()
	defer n.mu.Unlock()
	return n.br
}

func (n *Network) Init(br *bridgev2.Bridge) {
	// The real connector's capabilities, which the client borrows, are filled in
	// by its Init and by nothing else.
	new(connector.WhatsAppConnector).Init(br)
	n.mu.Lock()
	defer n.mu.Unlock()
	n.br = br
}

func (n *Network) Start(context.Context) error { return nil }

func (n *Network) GetName() bridgev2.BridgeName {
	return bridgev2.BridgeName{DisplayName: "WhatsApp", NetworkID: "whatsapp", BeeperBridgeType: "whatsapp"}
}

func (n *Network) GetDBMetaTypes() database.MetaTypes {
	return database.MetaTypes{
		Ghost:     func() any { return &waid.GhostMetadata{} },
		Message:   func() any { return &waid.MessageMetadata{} },
		Reaction:  func() any { return &waid.ReactionMetadata{} },
		Portal:    func() any { return &waid.PortalMetadata{} },
		UserLogin: func() any { return &waid.UserLoginMetadata{} },
	}
}

func (n *Network) GetCapabilities() *bridgev2.NetworkGeneralCapabilities {
	return new(connector.WhatsAppConnector).GetCapabilities()
}

func (n *Network) GetConfig() (string, any, configupgrade.Upgrader) { return "", nil, nil }
func (n *Network) GetBridgeInfoVersion() (int, int)                 { return 1, 1 }

func (n *Network) LoadUserLogin(_ context.Context, login *bridgev2.UserLogin) error {
	login.Client = &client{n: n, login: login}
	return nil
}

type client struct {
	n     *Network
	login *bridgev2.UserLogin
}

func (c *client) Connect(context.Context) {
	c.n.mu.Lock()
	defer c.n.mu.Unlock()
	c.n.connects++
}

func (c *client) Disconnect()                  {}
func (c *client) IsLoggedIn() bool             { return true }
func (c *client) LogoutRemote(context.Context) {}

func (c *client) IsThisUser(_ context.Context, userID networkid.UserID) bool {
	return userID == selfID
}

func (c *client) GetChatInfo(_ context.Context, portal *bridgev2.Portal) (*bridgev2.ChatInfo, error) {
	name := string(portal.ID)
	return &bridgev2.ChatInfo{Name: &name, CanBackfill: true}, nil
}

// GetUserInfo names a person as the address book does, or by their number.
func (c *client) GetUserInfo(_ context.Context, ghost *bridgev2.Ghost) (*bridgev2.UserInfo, error) {
	c.n.mu.Lock()
	name, ok := c.n.contacts[string(ghost.ID)]
	c.n.mu.Unlock()
	if !ok {
		name = string(ghost.ID)
	}
	return &bridgev2.UserInfo{Name: &name}, nil
}

// GetCapabilities answers as the real connector does, so the library applies
// its real limits. The real one reads unexported state for a one-to-one chat,
// so it is asked about a chat that is not one.
func (c *client) GetCapabilities(ctx context.Context, portal *bridgev2.Portal) *event.RoomFeatures {
	meta, ok := portal.Metadata.(*waid.PortalMetadata)
	if !ok {
		meta = &waid.PortalMetadata{}
	}
	other := &bridgev2.Portal{Portal: &database.Portal{
		PortalKey: portal.PortalKey, RoomType: database.RoomTypeDefault, Metadata: meta,
	}}
	return new(connector.WhatsAppClient).GetCapabilities(ctx, other)
}

// IsAddressBookContact says whether a one-to-one chat is with someone in the
// address book. It asks nobody.
func (c *client) IsAddressBookContact(_ context.Context, portalID networkid.PortalID) (bool, error) {
	c.n.mu.Lock()
	defer c.n.mu.Unlock()
	_, ok := c.n.contacts[string(portalID)]
	return ok, nil
}

// OwnerWroteInHistory says whether the owner wrote in a chat's history, as set
// by SetOwnerWrote.
func (c *client) OwnerWroteInHistory(_ context.Context, portalID networkid.PortalID) (bool, error) {
	c.n.mu.Lock()
	defer c.n.mu.Unlock()
	return c.n.ownerWrote[string(portalID)], nil
}

func (c *client) HandleMatrixMessage(ctx context.Context, msg *bridgev2.MatrixMessage) (*bridgev2.MatrixMessageResponse, error) {
	c.n.mu.Lock()
	c.n.attempts++
	held := c.n.heldSends
	c.n.mu.Unlock()
	if held != nil {
		<-held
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
	if file != nil {
		c.n.files = append(c.n.files, *file)
	}
	return &bridgev2.MatrixMessageResponse{
		DB: &database.Message{ID: networkid.MessageID(rand.Text()), SenderID: selfID, Metadata: &waid.MessageMetadata{}},
	}, nil
}

// readFile reads a message's file before it is uploaded. It returns nil for a
// message without one.
func (c *client) readFile(ctx context.Context, msg *bridgev2.MatrixMessage) (*SentFile, error) {
	content := msg.Content
	if content.URL == "" {
		return nil, nil
	}
	data, err := c.login.Bridge.Bot.DownloadMedia(ctx, content.URL, content.File)
	if err != nil {
		return nil, err
	}
	file := &SentFile{MsgType: content.MsgType, Name: content.FileName, Body: content.Body,
		Voice: content.MSC3245Voice != nil, Data: data}
	if content.Info != nil {
		file.MIME = content.Info.MimeType
		file.Width, file.Height, file.DurationMS = content.Info.Width, content.Info.Height, content.Info.Duration
	}
	return file, nil
}

func (c *client) HandleMatrixReadReceipt(_ context.Context, msg *bridgev2.MatrixReadReceipt) error {
	c.n.mu.Lock()
	defer c.n.mu.Unlock()
	if msg.ExactMessage != nil {
		c.n.receipts = append(c.n.receipts, string(msg.ExactMessage.ID))
	}
	return nil
}

// FetchMessages returns the next page of the chat's history.
func (c *client) FetchMessages(_ context.Context, params bridgev2.FetchMessagesParams) (*bridgev2.FetchMessagesResponse, error) {
	chatID := string(params.Portal.ID)
	c.n.mu.Lock()
	c.n.fetches[chatID]++
	page := c.n.fetches[chatID]
	ended, scripted := c.n.ended[chatID], c.n.pages[chatID]
	seeded, isSeeded := c.n.seeded[chatID]
	c.n.mu.Unlock()
	if isSeeded {
		return serveSeeded(chatID, seeded, ended, params), nil
	}
	// The phone handed over nothing for this chat: a new chat starts empty.
	if params.Forward {
		return &bridgev2.FetchMessagesResponse{}, nil
	}

	var texts []string
	more := !ended
	if scripted != nil {
		if page <= len(scripted) {
			texts = scripted[page-1]
		}
		more = more && page < len(scripted)
	} else {
		texts = []string{fmt.Sprintf("old %d.2", page), fmt.Sprintf("old %d.1", page)}
	}
	before := time.Now()
	if params.AnchorMessage != nil {
		before = params.AnchorMessage.Timestamp
	}
	resp := &bridgev2.FetchMessagesResponse{HasMore: more}
	for i, text := range texts {
		resp.Messages = append(resp.Messages, &bridgev2.BackfillMessage{
			ConvertedMessage: &bridgev2.ConvertedMessage{Parts: []*bridgev2.ConvertedMessagePart{{
				Type:       event.EventMessage,
				Content:    &event.MessageEventContent{MsgType: event.MsgText, Body: text},
				DBMetadata: &waid.MessageMetadata{},
			}}},
			Sender:    bridgev2.EventSender{Sender: "bob"},
			ID:        networkid.MessageID(fmt.Sprintf("%s-%d-%d", chatID, page, i)),
			Timestamp: before.Add(-time.Duration(len(texts)-i) * time.Second),
		})
	}
	return resp, nil
}

// SearchUsers looks in the address book only.
func (c *client) SearchUsers(_ context.Context, query string) ([]*bridgev2.ResolveIdentifierResponse, error) {
	c.n.mu.Lock()
	defer c.n.mu.Unlock()
	var ids []string
	for userID, name := range c.n.contacts {
		if strings.Contains(strings.ToLower(name), strings.ToLower(query)) {
			ids = append(ids, userID)
		}
	}
	sort.Strings(ids)
	var found []*bridgev2.ResolveIdentifierResponse
	for _, userID := range ids {
		found = append(found, &bridgev2.ResolveIdentifierResponse{
			UserID:   networkid.UserID(userID),
			UserInfo: &bridgev2.UserInfo{Name: ptr.Ptr(c.n.contacts[userID])},
		})
	}
	return found, nil
}

// ResolveIdentifier asks the network whether a number is on WhatsApp. The
// answer is yes unless ResolveFails says otherwise.
func (c *client) ResolveIdentifier(_ context.Context, identifier string, createChat bool) (*bridgev2.ResolveIdentifierResponse, error) {
	c.n.mu.Lock()
	c.n.lookups = append(c.n.lookups, identifier)
	err, name := c.n.resolveErr, c.n.contacts[identifier]
	c.n.mu.Unlock()
	if err != nil {
		return nil, err
	}
	resp := &bridgev2.ResolveIdentifierResponse{UserID: networkid.UserID(identifier)}
	if name != "" {
		resp.UserInfo = &bridgev2.UserInfo{Name: &name}
	}
	if createChat {
		resp.Chat = &bridgev2.CreateChatResponse{
			PortalKey:  c.n.key(identifier),
			PortalInfo: c.chatInfo(true, name, identifier),
		}
	}
	return resp, nil
}

// CreateGroup makes a group of the given name.
func (c *client) CreateGroup(_ context.Context, params *bridgev2.GroupCreateParams) (*bridgev2.CreateChatResponse, error) {
	var name string
	if params.Name != nil {
		name = params.Name.Name
	}
	members := make([]string, len(params.Participants))
	for i, p := range params.Participants {
		members[i] = string(p)
	}
	c.n.mu.Lock()
	c.n.groups = append(c.n.groups, name)
	c.n.members = append(c.n.members, members)
	number, err := len(c.n.groups), c.n.groupErr
	c.n.mu.Unlock()
	if err != nil {
		return nil, err
	}
	return &bridgev2.CreateChatResponse{
		PortalKey:  c.n.key(fmt.Sprintf("group-%d", number)),
		PortalInfo: c.chatInfo(false, name, members...),
	}, nil
}

// HandleMatrixRoomName takes a chat's new name. The real connector sends it to
// the group.
func (c *client) HandleMatrixRoomName(_ context.Context, msg *bridgev2.MatrixRoomName) (bool, error) {
	c.n.mu.Lock()
	defer c.n.mu.Unlock()
	c.n.renames = append(c.n.renames, msg.Content.Name)
	return true, nil
}

// chatInfo describes a new chat.
func (c *client) chatInfo(direct bool, name string, others ...string) *bridgev2.ChatInfo {
	members := &bridgev2.ChatMemberList{MemberMap: bridgev2.ChatMemberMap{}}
	members.MemberMap.Set(bridgev2.ChatMember{EventSender: bridgev2.EventSender{IsFromMe: true, Sender: selfID, SenderLogin: loginID}})
	for _, other := range others {
		members.MemberMap.Set(bridgev2.ChatMember{
			EventSender: bridgev2.EventSender{Sender: networkid.UserID(other)},
			Membership:  event.MembershipJoin,
		})
	}
	roomType := database.RoomTypeDefault
	if direct {
		roomType = database.RoomTypeDM
		members.OtherUserID = networkid.UserID(others[0])
		members.IsFull = true
	}
	info := &bridgev2.ChatInfo{Members: members, Type: &roomType, CanBackfill: true}
	if name != "" {
		info.Name = &name
	}
	return info
}

// serveSeeded answers a request from the history a test stored for a chat. The
// message of seed i is stamped i minutes before the newest, which is a minute
// ago, so the stamps order them and nothing is newer than a live message.
func serveSeeded(chatID string, texts []string, ended bool, params bridgev2.FetchMessagesParams) *bridgev2.FetchMessagesResponse {
	newest := time.Now().Add(-time.Minute)
	stamp := func(i int) time.Time { return newest.Add(-time.Duration(len(texts)-1-i) * time.Minute) }
	// The messages older than the anchor are the candidates; a forward request
	// after a message has nothing newer in the history.
	end := len(texts)
	if params.Forward && params.AnchorMessage != nil {
		end = 0
	} else if params.AnchorMessage != nil {
		end = 0
		for end < len(texts) && stamp(end).Before(params.AnchorMessage.Timestamp) {
			end++
		}
	}
	start := max(0, end-max(params.Count, 1))
	resp := &bridgev2.FetchMessagesResponse{HasMore: start > 0 && !ended}
	for i := start; i < end; i++ {
		resp.Messages = append(resp.Messages, &bridgev2.BackfillMessage{
			ConvertedMessage: &bridgev2.ConvertedMessage{Parts: []*bridgev2.ConvertedMessagePart{{
				Type:       event.EventMessage,
				Content:    &event.MessageEventContent{MsgType: event.MsgText, Body: texts[i]},
				DBMetadata: &waid.MessageMetadata{},
			}}},
			Sender:    bridgev2.EventSender{Sender: "bob"},
			ID:        networkid.MessageID(fmt.Sprintf("%s-seed-%d", chatID, i)),
			Timestamp: stamp(i),
		})
	}
	return resp
}
