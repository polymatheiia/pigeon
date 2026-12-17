package fakenet

import (
	"context"
	"slices"
	"time"

	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/bridgev2/simplevent"
	"maunium.net/go/mautrix/event"
)

var _ bridgev2.EditHandlingNetworkAPI = (*client)(nil)
var _ bridgev2.ReactionHandlingNetworkAPI = (*client)(nil)
var _ bridgev2.RedactionHandlingNetworkAPI = (*client)(nil)

// Action is a message action as it reached the network. Kind is "reply",
// "edit", "react", "unreact" or "unsend". Target is the network's ID of the
// message it is about.
type Action struct {
	Kind, Chat, Target, Text string
}

type actions struct {
	log     []Action
	err     error
	sentIDs []string
}

// Actions returns the message actions that reached the network, in order.
func (n *Network) Actions() []Action {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.acts.log)
}

// SentIDs returns the network's IDs of the messages the owner sent, in order.
func (n *Network) SentIDs() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.acts.sentIDs)
}

// FailActions makes every edit, reaction and unsend fail with err. Nil ends that.
func (n *Network) FailActions(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.acts.err = err
}

// act records an action, or fails it.
func (c *client) act(a Action) error {
	c.n.mu.Lock()
	defer c.n.mu.Unlock()
	if err := c.n.acts.err; err != nil {
		return bridgev2.WrapErrorInStatus(err).WithStatus(event.MessageStatusFail).WithIsCertain(true)
	}
	c.n.acts.log = append(c.n.acts.log, a)
	return nil
}

func (c *client) HandleMatrixEdit(_ context.Context, msg *bridgev2.MatrixEdit) error {
	return c.act(Action{"edit", string(msg.Portal.ID), string(msg.EditTarget.ID), msg.Content.Body})
}

func (c *client) PreHandleMatrixReaction(ctx context.Context, msg *bridgev2.MatrixReaction) (bridgev2.MatrixReactionPreResponse, error) {
	// The bridge keeps reactions by sender, and the sender must be a ghost.
	if _, err := c.login.Bridge.GetGhostByID(ctx, selfID); err != nil {
		return bridgev2.MatrixReactionPreResponse{}, err
	}
	return bridgev2.MatrixReactionPreResponse{SenderID: selfID, Emoji: msg.Content.RelatesTo.Key, MaxReactions: 1}, nil
}

func (c *client) HandleMatrixReaction(_ context.Context, msg *bridgev2.MatrixReaction) (*database.Reaction, error) {
	err := c.act(Action{"react", string(msg.Portal.ID), string(msg.TargetMessage.ID), msg.Content.RelatesTo.Key})
	return &database.Reaction{}, err
}

func (c *client) HandleMatrixReactionRemove(_ context.Context, msg *bridgev2.MatrixReactionRemove) error {
	return c.act(Action{"unreact", string(msg.Portal.ID), string(msg.TargetReaction.MessageID), msg.TargetReaction.Emoji})
}

func (c *client) HandleMatrixMessageRemove(_ context.Context, msg *bridgev2.MatrixMessageRemove) error {
	return c.act(Action{"unsend", string(msg.Portal.ID), string(msg.TargetMessage.ID), ""})
}

func (n *Network) meta(chatID string, kind bridgev2.RemoteEventType, sender bridgev2.EventSender) simplevent.EventMeta {
	return simplevent.EventMeta{
		Type:      kind,
		PortalKey: networkid.PortalKey{ID: networkid.PortalID(chatID), Receiver: loginID},
		Sender:    sender,
		Timestamp: time.Now(),
	}
}

func from(senderID string) bridgev2.EventSender {
	return bridgev2.EventSender{Sender: networkid.UserID(senderID)}
}

func ownSender() bridgev2.EventSender {
	return bridgev2.EventSender{IsFromMe: true, Sender: selfID, SenderLogin: loginID}
}

func (n *Network) reaction(kind bridgev2.RemoteEventType, chatID, target, emoji string, sender bridgev2.EventSender) {
	br := n.bridge()
	br.QueueRemoteEvent(br.GetCachedUserLoginByID(loginID), &simplevent.Reaction{
		EventMeta:     n.meta(chatID, kind, sender),
		TargetMessage: networkid.MessageID(target),
		Emoji:         emoji,
	})
}

// DeliverReaction is someone else reacting to a message.
func (n *Network) DeliverReaction(chatID, targetMsgID, senderID, emoji string) {
	n.reaction(bridgev2.RemoteEventReaction, chatID, targetMsgID, emoji, from(senderID))
}

// DeliverOwnReaction is the owner reacting on another device.
func (n *Network) DeliverOwnReaction(chatID, targetMsgID, emoji string) {
	n.reaction(bridgev2.RemoteEventReaction, chatID, targetMsgID, emoji, ownSender())
}

// RemoveReaction is someone taking their reaction back.
func (n *Network) RemoveReaction(chatID, targetMsgID, senderID, emoji string) {
	n.reaction(bridgev2.RemoteEventReactionRemove, chatID, targetMsgID, emoji, from(senderID))
}

// DeliverEdit is someone changing the text of a message.
func (n *Network) DeliverEdit(chatID, msgID, senderID, text string) {
	br := n.bridge()
	br.QueueRemoteEvent(br.GetCachedUserLoginByID(loginID), &simplevent.Message[string]{
		EventMeta:     n.meta(chatID, bridgev2.RemoteEventEdit, from(senderID)),
		TargetMessage: networkid.MessageID(msgID),
		Data:          text,
		ConvertEditFunc: func(_ context.Context, _ *bridgev2.Portal, _ bridgev2.MatrixAPI, existing []*database.Message, body string) (*bridgev2.ConvertedEdit, error) {
			part := &bridgev2.ConvertedMessagePart{Type: event.EventMessage,
				Content: &event.MessageEventContent{MsgType: event.MsgText, Body: body}}
			return &bridgev2.ConvertedEdit{ModifiedParts: []*bridgev2.ConvertedEditPart{part.ToEditPart(existing[0])}}, nil
		},
	})
}

// DeliverUnsend is someone taking a message back, or a message running out.
func (n *Network) DeliverUnsend(chatID, msgID, senderID string) {
	br := n.bridge()
	br.QueueRemoteEvent(br.GetCachedUserLoginByID(loginID), &simplevent.MessageRemove{
		EventMeta:     n.meta(chatID, bridgev2.RemoteEventMessageRemove, from(senderID)),
		TargetMessage: networkid.MessageID(msgID),
	})
}

// DeliverReply receives a message from someone else that replies to another.
func (n *Network) DeliverReply(chatID, msgID, senderID, text, replyToID string) {
	br := n.bridge()
	reply := networkid.MessageOptionalPartID{MessageID: networkid.MessageID(replyToID)}
	br.QueueRemoteEvent(br.GetCachedUserLoginByID(loginID), &simplevent.Message[string]{
		EventMeta: n.meta(chatID, bridgev2.RemoteEventMessage, from(senderID)),
		ID:        networkid.MessageID(msgID),
		Data:      text,
		ConvertMessageFunc: func(_ context.Context, _ *bridgev2.Portal, _ bridgev2.MatrixAPI, body string) (*bridgev2.ConvertedMessage, error) {
			return &bridgev2.ConvertedMessage{ReplyTo: &reply, Parts: []*bridgev2.ConvertedMessagePart{{
				Type:    event.EventMessage,
				Content: &event.MessageEventContent{MsgType: event.MsgText, Body: body},
			}}}, nil
		},
	})
}
