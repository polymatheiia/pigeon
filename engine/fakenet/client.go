package fakenet

import (
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"time"

	"github.com/rs/zerolog"
	"go.mau.fi/mautrix-meta/pkg/connector"
	"go.mau.fi/mautrix-meta/pkg/metaid"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/bridgev2/status"
	"maunium.net/go/mautrix/event"
)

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
