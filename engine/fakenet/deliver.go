package fakenet

import (
	"context"
	"time"

	"go.mau.fi/mautrix-meta/pkg/messagix/table"
	"go.mau.fi/mautrix-meta/pkg/metaid"
	"go.mau.fi/util/ptr"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/bridgev2/simplevent"
	"maunium.net/go/mautrix/event"
)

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
