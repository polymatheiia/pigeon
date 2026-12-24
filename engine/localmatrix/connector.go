// Package localmatrix stands in for a Matrix homeserver: it keeps what bridgev2
// sends in the local store.
package localmatrix

import (
	"context"
	"crypto/sha256"
	"database/sql"
	"embed"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/rs/zerolog"
	"go.mau.fi/mautrix-meta/pkg/metaid"
	"go.mau.fi/util/dbutil"
	"maunium.net/go/mautrix"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/bridgev2/status"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"

	"pigeon/engine/sealed"
	"pigeon/engine/store"
)

const (
	serverName  = "local"
	ghostPrefix = "@um_"
	botMXID     = id.UserID("@umbot:" + serverName)
	// placeholderURI stands for a file that is not kept.
	placeholderURI = id.ContentURIString("mxc://" + serverName + "/none")
	// mediaURIPrefix starts the URI of a file on the network: what follows is
	// its media ID, so the file can be asked for later.
	mediaURIPrefix = "mxc://" + serverName + "/m"
	// outgoingURIPrefix starts the URI of a file we are sending: what follows is
	// its name in MediaDir.
	outgoingURIPrefix = "mxc://" + serverName + "/f"
	// avatarURIPrefix starts the URI of the picture of a person that the network gave: what follows is
	// the SHA-256 of the picture. It names a row of um_mx_avatar.
	avatarURIPrefix = "mxc://" + serverName + "/a"
	// maxAvatarBytes is the largest picture of a person that is kept.
	maxAvatarBytes = 8 << 20
	// sharePartPrefix starts the part ID that mautrix-meta gives a shared post
	// or link. Its media ID does not tell it from an attachment.
	sharePartPrefix = "xma_attachment_"
)

// Event tells the app that something changed. It never carries message text.
type Event struct {
	Type      string `json:"type"` // chat|message|reaction|read|send_status|state
	ChatID    string `json:"chatID"`
	MessageID string `json:"messageID"`
	Status    string `json:"status"`
	Detail    string `json:"detail"`
	// Network tells which account the event is from, when there are several.
	// Empty on Messenger's.
	Network string `json:"network,omitempty"`
	// Notify marks a message event that is new to the owner.
	Notify bool `json:"notify,omitempty"`
	// Emoji and Name are, in a reaction event, the reaction and who made it.
	Emoji string `json:"emoji,omitempty"`
	Name  string `json:"name,omitempty"`
	// GoError is the error behind a state. It can hold URLs, so the app does
	// not get it.
	GoError string `json:"-"`
}

// RequestPolicy says which chats are message requests, for a network that has no
// such folder of its own.
type RequestPolicy interface {
	// IsRequest is asked when a chat is first stored, and for each incoming
	// message while it is one. key is the chat's on the network: while a chat is
	// first stored the bridge does not know its room yet, so the room ID cannot
	// say which chat it is. ownMessageStored says that the owner wrote in it.
	IsRequest(ctx context.Context, roomID id.RoomID, key networkid.PortalKey, chat store.Chat, ownMessageStored bool) (bool, error)
}

//go:embed *.sql
var upgradeFiles embed.FS

var upgrades = dbutil.BuildUpgradeTable().WithFS(upgradeFiles).Finish()

// Connector is a bridgev2.MatrixConnector. A chat's ID is its room ID.
type Connector struct {
	st   *store.Store
	db   *dbutil.Database
	me   id.UserID
	sink func(Event)
	log  zerolog.Logger
	// OnSendError gets the error of everything that could not be delivered to
	// the network. Set it before the bridge starts.
	OnSendError func(error)
	// MediaDir holds the files being sent. Set it before the bridge starts.
	MediaDir string
	// Files opens them. Set it before the bridge starts.
	Files *sealed.Box
	// RequestPolicy decides which chats are message requests. Nil: the bridge's
	// own message-request flag decides. Set it before the bridge starts.
	RequestPolicy RequestPolicy
	// SharePreviews stores a shared post or link as text only: its caption and
	// its link, with no preview image. Set it before the bridge starts.
	SharePreviews bool
	// HideViewOnce stores a message that may be seen once as a line that says so,
	// with nothing to fetch. Set it before the bridge starts.
	HideViewOnce bool
	// UnsendLine keeps a line where a message was unsent, as Messenger and
	// WhatsApp do. Otherwise it is removed with no line. Set it before the
	// bridge starts.
	UnsendLine bool

	waitMu  sync.Mutex
	waiting map[string]chan error // by event ID: who waits for the network's answer
}

func New(st *store.Store, me id.UserID, sink func(Event)) *Connector {
	if sink == nil {
		sink = func(Event) {}
	}
	return &Connector{st: st, me: me, sink: sink, log: zerolog.Nop()}
}

func (c *Connector) Init(br *bridgev2.Bridge) {
	c.log = br.Log.With().Str("component", "localmatrix").Logger()
}

// Start creates or upgrades the um_mx_ tables.
func (c *Connector) Start(ctx context.Context) error {
	c.db = c.st.DB().Child("um_mx_version", upgrades, dbutil.NoopLogger)
	if err := c.db.Upgrade(ctx); err != nil {
		return fmt.Errorf("upgrade local matrix tables: %w", err)
	}
	return nil
}

func (c *Connector) PreStop() {}
func (c *Connector) Stop()    {}

func (c *Connector) ServerName() string { return serverName }

func (c *Connector) GetCapabilities() *bridgev2.MatrixCapabilities {
	return &bridgev2.MatrixCapabilities{BatchSending: true}
}

func (c *Connector) BotIntent() bridgev2.MatrixAPI {
	return &intent{c: c, mxid: botMXID}
}

func (c *Connector) GhostIntent(userID networkid.UserID) bridgev2.MatrixAPI {
	return &intent{c: c, mxid: c.FormatGhostMXID(userID)}
}

func (c *Connector) NewUserIntent(_ context.Context, userID id.UserID, accessToken string) (bridgev2.MatrixAPI, string, error) {
	return &intent{c: c, mxid: userID, doublePuppet: true}, accessToken, nil
}

func (c *Connector) FormatGhostMXID(userID networkid.UserID) id.UserID {
	return id.UserID(ghostPrefix + id.EncodeUserLocalpart(string(userID)) + ":" + serverName)
}

func (c *Connector) ParseGhostMXID(userID id.UserID) (networkid.UserID, bool) {
	localpart, ok := strings.CutPrefix(string(userID), ghostPrefix)
	if !ok {
		return "", false
	}
	localpart, ok = strings.CutSuffix(localpart, ":"+serverName)
	if !ok {
		return "", false
	}
	decoded, err := id.DecodeUserLocalpart(localpart)
	return networkid.UserID(decoded), err == nil
}

func (c *Connector) GenerateDeterministicRoomID(key networkid.PortalKey) id.RoomID {
	return id.RoomID("!" + hashID(string(key.ID), string(key.Receiver)) + ":" + serverName)
}

func (c *Connector) GenerateDeterministicEventID(roomID id.RoomID, key networkid.PortalKey, messageID networkid.MessageID, partID networkid.PartID) id.EventID {
	return id.EventID("$" + hashID(string(roomID), string(key.ID), string(key.Receiver), string(messageID), string(partID)))
}

func (c *Connector) GenerateReactionEventID(roomID id.RoomID, target *database.Message, sender networkid.UserID, emojiID networkid.EmojiID) id.EventID {
	var targetID id.EventID
	if target != nil {
		targetID = target.MXID
	}
	return id.EventID("$" + hashID(string(roomID), string(targetID), string(sender), string(emojiID)))
}

func hashID(parts ...string) string {
	sum := sha256.Sum256([]byte(strings.Join(parts, "\x00")))
	return base64.RawURLEncoding.EncodeToString(sum[:])
}

func (c *Connector) GenerateContentURI(_ context.Context, mediaID networkid.MediaID) (id.ContentURIString, error) {
	return id.ContentURIString(mediaURIPrefix + base64.RawURLEncoding.EncodeToString(mediaID)), nil
}

func (c *Connector) ParseContentURI(_ context.Context, uri id.ContentURIString) (networkid.MediaID, error) {
	encoded, ok := strings.CutPrefix(string(uri), mediaURIPrefix)
	if !ok || encoded == "" {
		return nil, errors.New("not the URI of a network file")
	}
	mediaID, err := base64.RawURLEncoding.DecodeString(encoded)
	if err != nil {
		return nil, fmt.Errorf("decode media ID: %w", err)
	}
	return mediaID, nil
}

// OutgoingURI is the URI under which the network connector reads the file of
// that name in MediaDir.
func OutgoingURI(name string) id.ContentURIString {
	return id.ContentURIString(outgoingURIPrefix + name)
}

// outgoingFile returns the path of the file an outgoing URI names. Nothing but a
// regular file directly in MediaDir is served. The errors name no file.
func (c *Connector) outgoingFile(uri id.ContentURIString) (string, error) {
	name, ok := strings.CutPrefix(string(uri), outgoingURIPrefix)
	if !ok || c.MediaDir == "" || name != filepath.Base(name) || name == "." || name == ".." {
		return "", errors.New("not the URI of a file being sent")
	}
	path := filepath.Join(c.MediaDir, name)
	// Not Stat: a link could point anywhere.
	info, err := os.Lstat(path)
	if err != nil {
		return "", fmt.Errorf("find the file being sent: %w", withoutPath(err))
	} else if !info.Mode().IsRegular() {
		return "", errors.New("not the URI of a file being sent")
	}
	return path, nil
}

func (c *Connector) SendBridgeStatus(_ context.Context, state *status.BridgeState) error {
	goError, _ := state.Info["go_error"].(string)
	c.sink(Event{Type: "state", Status: string(state.StateEvent), Detail: string(state.Error), GoError: goError})
	return nil
}

func (c *Connector) SendMessageStatus(ctx context.Context, ms *bridgev2.MessageStatus, evt *bridgev2.MessageStatusEventInfo) {
	if ms.InternalError != nil && c.OnSendError != nil {
		// Deferred, so that the message is marked before the engine reacts.
		defer c.OnSendError(ms.InternalError)
	}
	if ms.Status != event.MessageStatusPending {
		c.answer(string(evt.SourceEventID), ms)
	}
	if evt.EventType != event.EventMessage || ms.Status == event.MessageStatusPending {
		return
	}
	result := "unknown"
	if ms.Status == event.MessageStatusSuccess {
		result = "sent"
	} else if ms.IsCertain {
		result = "failed"
	}
	// A halt stops the bridge while the status is on its way.
	if err := c.st.SetStatus(context.WithoutCancel(ctx), string(evt.SourceEventID), result); err != nil {
		c.log.Err(err).Msg("Failed to store send status")
		return
	}
	c.sink(Event{Type: "send_status", ChatID: string(evt.RoomID), MessageID: string(evt.SourceEventID), Status: result})
}

// BatchSend stores a page of history.
func (c *Connector) BatchSend(ctx context.Context, roomID id.RoomID, req *mautrix.ReqBeeperBatchSend, extras []*bridgev2.MatrixSendExtra) (*mautrix.RespBeeperBatchSend, error) {
	resp := &mautrix.RespBeeperBatchSend{}
	live := req.Forward && req.SendNotification
	var last id.EventID
	for i, evt := range req.Events {
		if evt.Type == event.EventReaction {
			if err := c.storeReaction(ctx, roomID, evt.ID, evt.Sender, evt.Content.Parsed, evt.Timestamp, live); err != nil {
				return nil, err
			}
		}
		if evt.Type == event.EventMessage || evt.Type == event.EventSticker {
			var extra *bridgev2.MatrixSendExtra
			if i < len(extras) {
				extra = extras[i]
			}
			err := c.storeMessage(ctx, roomID, evt.ID, evt.Sender, evt.Type, partID(extra), evt.Content.AsMessage(), evt.Content.Raw, evt.Timestamp, live)
			if err != nil {
				return nil, err
			}
			last = evt.ID
		}
		resp.EventIDs = append(resp.EventIDs, evt.ID)
	}
	if req.MarkReadBy == c.me && last != "" {
		if err := c.markReadUpTo(ctx, roomID, last); err != nil {
			return nil, err
		}
	}
	return resp, nil
}

// partID returns the network's ID of the message part being sent, or "".
func partID(extra *bridgev2.MatrixSendExtra) networkid.PartID {
	if extra == nil || extra.MessageMeta == nil {
		return ""
	}
	return extra.MessageMeta.PartID
}

// storeMessage stores a message. A live one, as opposed to history, leaves the
// chat unread and notifies if it is new and from someone else.
func (c *Connector) storeMessage(ctx context.Context, roomID id.RoomID, eventID id.EventID, sender id.UserID, eventType event.Type, part networkid.PartID, content *event.MessageEventContent, raw map[string]any, timestampMS int64, live bool) error {
	name, err := c.profileName(ctx, sender)
	if err != nil {
		return err
	}
	if timestampMS == 0 {
		timestampMS = time.Now().UnixMilli()
	}
	body, media := content.Body, c.mediaOf(ctx, eventType, part, content)
	if c.HideViewOnce && content.BeeperViewLimited != nil {
		body, media = viewOnceLine, nil
	}
	if c.SharePreviews {
		if text, share := shareText(raw, content.Body); share {
			body, media = text, nil
		}
	}
	inserted, err := c.st.UpsertMessage(ctx, store.Message{
		ID:          string(eventID),
		ChatID:      string(roomID),
		SenderID:    string(sender),
		SenderName:  name,
		Body:        body,
		TimestampMS: timestampMS,
		FromMe:      sender == c.me,
		Media:       media,
		Call:        callOf(content),
	})
	if err != nil {
		return fmt.Errorf("store message: %w", err)
	}
	if target := content.RelatesTo.GetReplyTo(); target != "" {
		if err = c.st.SetReplyTo(ctx, string(eventID), string(target)); err != nil {
			return fmt.Errorf("store reply: %w", err)
		}
	}
	// A send that ended "unknown" may have arrived: its echo is that message, not a second one.
	if inserted && sender == c.me && eventType == event.EventMessage && content.MsgType == event.MsgText {
		absorbed, err := c.st.AbsorbUnknownSend(ctx, string(roomID), content.Body, timestampMS, string(eventID), unknownSendWindowMS)
		if err != nil {
			return fmt.Errorf("match an unknown send: %w", err)
		} else if absorbed != "" {
			c.sink(Event{Type: "message", ChatID: string(roomID), MessageID: absorbed})
		}
	}
	// Before the event is sunk: it makes the app look at the chat.
	if err = c.reviewRequest(ctx, roomID, sender == c.me); err != nil {
		return err
	}
	notify := live && inserted && sender != c.me
	if notify {
		if _, err = c.st.SetUnread(ctx, string(roomID), true); err != nil {
			return fmt.Errorf("mark chat unread: %w", err)
		}
	}
	c.sink(Event{Type: "message", ChatID: string(roomID), MessageID: string(eventID), Notify: notify})
	return nil
}

// viewOnceLine stands for a view-once message.
const viewOnceLine = "View-once message: open it in the app on your phone."

// unknownSendWindowMS is how far apart in time an "unknown" send and the
// message that turns out to be it can be: the phone's clock against the network's.
const unknownSendWindowMS = 10 * 60 * 1000

// mediaOf returns the reference to a message's file, or nil if the message has
// none that can be fetched or is a share, which stays a label. It requests
// nothing.
func (c *Connector) mediaOf(ctx context.Context, eventType event.Type, part networkid.PartID, content *event.MessageEventContent) *store.Media {
	if strings.HasPrefix(string(part), sharePartPrefix) {
		return nil
	}
	uri := content.URL
	if content.File != nil {
		uri = content.File.URL
	}
	mediaID, err := c.ParseContentURI(ctx, uri)
	if err != nil {
		return nil
	}
	media := &store.Media{Kind: "file", Name: content.GetFileName(), Ref: ownPartID(mediaID, part)}
	switch {
	case eventType == event.EventSticker, content.MsgType == event.MsgImage:
		media.Kind = "photo"
	case content.MsgType == event.MsgVideo:
		media.Kind = "video"
	case content.MsgType == event.MsgAudio && content.MSC3245Voice != nil:
		media.Kind = "voice"
	case content.MsgType == event.MsgAudio:
		media.Kind = "audio"
	}
	if content.Info != nil {
		media.MIME, media.Size = content.Info.MimeType, int64(content.Info.Size)
	}
	return media
}

// ownPartID makes an encrypted chat's media ID name the message's own part.
// mautrix-meta builds it before it numbers the parts, and downloads the first
// part for an ID that names none, such as that of an album's second photo.
func ownPartID(mediaID networkid.MediaID, part networkid.PartID) networkid.MediaID {
	info, err := metaid.ParseMediaID(mediaID)
	if err != nil || info.Type != metaid.DirectMediaTypeWhatsAppV2 || info.PartID == part {
		return mediaID
	}
	return metaid.MakeMediaID(info.Type, info.UserID, info.MessageID, part)
}

// markReadUpTo records that the owner has read the chat up to eventID.
func (c *Connector) markReadUpTo(ctx context.Context, roomID id.RoomID, eventID id.EventID) error {
	changed, err := c.st.MarkReadUpTo(ctx, string(roomID), string(eventID))
	if err != nil {
		return fmt.Errorf("mark chat read: %w", err)
	} else if changed {
		c.sink(Event{Type: "read", ChatID: string(roomID)})
	}
	return nil
}

// ForgetRoom drops what the connector keeps about a deleted room.
func (c *Connector) ForgetRoom(ctx context.Context, roomID id.RoomID) error {
	return c.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		if _, err := c.db.Exec(ctx, "DELETE FROM um_mx_state WHERE room_id = $1", roomID); err != nil {
			return err
		}
		_, err := c.db.Exec(ctx, "DELETE FROM um_mx_room WHERE id = $1", roomID)
		return err
	})
}

func (c *Connector) profileName(ctx context.Context, userID id.UserID) (name string, err error) {
	err = c.db.QueryRow(ctx, "SELECT name FROM um_mx_profile WHERE user_id = $1", userID).Scan(&name)
	if errors.Is(err, sql.ErrNoRows) {
		err = nil
	}
	return
}

// Avatar returns the picture the network gave the person when it met them, and whether there is one.
func (c *Connector) Avatar(ctx context.Context, userID networkid.UserID) (data []byte, found bool, err error) {
	if c.db == nil {
		return nil, false, nil
	}
	err = c.db.QueryRow(ctx, `
		SELECT a.data FROM um_mx_profile p JOIN um_mx_avatar a ON a.uri = p.avatar_uri WHERE p.user_id = $1
	`, c.FormatGhostMXID(userID)).Scan(&data)
	if errors.Is(err, sql.ErrNoRows) {
		return nil, false, nil
	}
	return data, err == nil, err
}

func (c *Connector) putState(ctx context.Context, roomID id.RoomID, eventType event.Type, stateKey string, content *event.Content) error {
	data, err := json.Marshal(content)
	if err != nil {
		return fmt.Errorf("encode %s state: %w", eventType.Type, err)
	}
	_, err = c.db.Exec(ctx, `
		INSERT INTO um_mx_state (room_id, type, state_key, content) VALUES ($1, $2, $3, $4)
		ON CONFLICT (room_id, type, state_key) DO UPDATE SET content = excluded.content
	`, roomID, eventType.Type, stateKey, string(data))
	return err
}

// getState decodes a state event into out and reports whether it exists.
func (c *Connector) getState(ctx context.Context, roomID id.RoomID, eventType event.Type, stateKey string, out any) (bool, error) {
	var data string
	err := c.db.QueryRow(ctx, "SELECT content FROM um_mx_state WHERE room_id = $1 AND type = $2 AND state_key = $3",
		roomID, eventType.Type, stateKey).Scan(&data)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	} else if err != nil {
		return false, err
	}
	return true, json.Unmarshal([]byte(data), out)
}

// syncChat copies what the room state says about a chat into the store.
func (c *Connector) syncChat(ctx context.Context, roomID id.RoomID) error {
	var isGroup, isSpace bool
	err := c.db.QueryRow(ctx, "SELECT is_group, is_space FROM um_mx_room WHERE id = $1", roomID).Scan(&isGroup, &isSpace)
	if errors.Is(err, sql.ErrNoRows) || isSpace {
		return nil
	} else if err != nil {
		return err
	}
	var name event.RoomNameEventContent
	if _, err = c.getState(ctx, roomID, event.StateRoomName, "", &name); err != nil {
		return err
	}
	chat := store.Chat{ID: string(roomID), Name: name.Name, IsGroup: isGroup}
	info, hasInfo, err := c.bridgeInfo(ctx, roomID)
	if err != nil {
		return err
	}
	if hasInfo {
		chat.Network, chat.AccountID = info.Protocol.ID, info.Channel.Receiver
	}
	request := info.Channel.MessageRequest
	// Only a chat that is new is up to the policy: a request that was accepted
	// stays accepted.
	setRequest := hasInfo
	if c.RequestPolicy != nil {
		_, stored, err := c.st.Chat(ctx, chat.ID)
		if err != nil {
			return fmt.Errorf("read chat: %w", err)
		}
		setRequest = !stored
		if setRequest {
			request = c.asPolicy(ctx, roomID, info, chat, false)
		}
	}
	if err = c.st.UpsertChat(ctx, chat); err != nil {
		return fmt.Errorf("store chat: %w", err)
	}
	if setRequest {
		if err = c.st.SetRequest(ctx, chat.ID, request); err != nil {
			return fmt.Errorf("store request flag: %w", err)
		}
	}
	c.sink(Event{Type: "chat", ChatID: string(roomID)})
	return nil
}

// bridgeInfo returns what the bridge says about the room's chat on the network.
func (c *Connector) bridgeInfo(ctx context.Context, roomID id.RoomID) (info event.BridgeEventContent, found bool, err error) {
	var data string
	err = c.db.QueryRow(ctx, "SELECT content FROM um_mx_state WHERE room_id = $1 AND type = $2 LIMIT 1",
		roomID, event.StateBridge.Type).Scan(&data)
	if errors.Is(err, sql.ErrNoRows) {
		return info, false, nil
	} else if err != nil {
		return info, false, err
	}
	if err = json.Unmarshal([]byte(data), &info); err != nil {
		return info, false, fmt.Errorf("decode bridge info: %w", err)
	}
	return info, true, nil
}

// asPolicy asks the policy whether a chat is a message request. Without an
// answer it is one: that is the side where nothing is sent and no one is told
// that the owner read it.
func (c *Connector) asPolicy(ctx context.Context, roomID id.RoomID, info event.BridgeEventContent, chat store.Chat, ownMessageStored bool) bool {
	// Without bridge info the key is empty, which a policy cannot place.
	key := networkid.PortalKey{ID: networkid.PortalID(info.Channel.ID), Receiver: networkid.UserLoginID(info.Channel.Receiver)}
	request, err := c.RequestPolicy.IsRequest(ctx, roomID, key, chat, ownMessageStored)
	if err != nil {
		c.log.Err(err).Msg("Failed to decide whether a chat is a message request")
		return true
	}
	return request
}

// reviewRequest lets what arrived in a chat that is a request end it: the owner
// writing, or the policy no longer holding it a request. Without a policy the
// bridge's flag stands.
func (c *Connector) reviewRequest(ctx context.Context, roomID id.RoomID, fromMe bool) error {
	if c.RequestPolicy == nil {
		return nil
	}
	chat, found, err := c.st.Chat(ctx, string(roomID))
	if err != nil || !found || !chat.Request {
		return err
	}
	if !fromMe {
		own, err := c.st.HasOwnMessage(ctx, chat.ID)
		if err != nil {
			return fmt.Errorf("look for own messages: %w", err)
		}
		info, _, err := c.bridgeInfo(ctx, roomID)
		if err != nil {
			return err
		}
		if c.asPolicy(ctx, roomID, info, chat, own) {
			return nil
		}
	}
	if err = c.st.SetRequest(ctx, chat.ID, false); err != nil {
		return fmt.Errorf("store request flag: %w", err)
	}
	c.sink(Event{Type: "chat", ChatID: string(roomID)})
	return nil
}

func (c *Connector) GetPowerLevels(ctx context.Context, roomID id.RoomID) (*event.PowerLevelsEventContent, error) {
	levels := &event.PowerLevelsEventContent{}
	_, err := c.getState(ctx, roomID, event.StatePowerLevels, "", levels)
	return levels, err
}

func (c *Connector) GetMemberInfo(ctx context.Context, roomID id.RoomID, userID id.UserID) (*event.MemberEventContent, error) {
	member := &event.MemberEventContent{}
	found, err := c.getState(ctx, roomID, event.StateMember, userID.String(), member)
	if !found {
		return nil, err
	}
	return member, err
}

func (c *Connector) GetMembers(ctx context.Context, roomID id.RoomID) (map[id.UserID]*event.MemberEventContent, error) {
	rows, err := c.db.Query(ctx, "SELECT state_key, content FROM um_mx_state WHERE room_id = $1 AND type = $2",
		roomID, event.StateMember.Type)
	type row struct {
		userID id.UserID
		data   string
	}
	list, err := dbutil.NewRowIterWithError(rows, func(scan dbutil.Scannable) (r row, err error) {
		err = scan.Scan(&r.userID, &r.data)
		return
	}, err).AsList()
	if err != nil {
		return nil, err
	}
	members := make(map[id.UserID]*event.MemberEventContent, len(list))
	for _, r := range list {
		member := &event.MemberEventContent{}
		if err = json.Unmarshal([]byte(r.data), member); err != nil {
			return nil, fmt.Errorf("decode member: %w", err)
		}
		members[r.userID] = member
	}
	return members, nil
}
