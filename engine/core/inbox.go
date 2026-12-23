package core

import (
	"context"
	"crypto/rand"
	"errors"
	"fmt"

	"go.mau.fi/mautrix-meta/pkg/messagix/table"
	"go.mau.fi/util/dbutil"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"

	"pigeon/engine/localmatrix"
	"pigeon/engine/store"
)

// ErrRequest means the chat is a message request, which takes no reply.
var ErrRequest = errors.New("accept the request before replying")

// ErrNotRequest means only a message request can be deleted here.
var ErrNotRequest = errors.New("only a message request can be deleted here")

// requestsByPolicy says that the network has no requests of its own: the
// profile's policy decides which chats are one, and they are accepted and
// deleted here, with nothing sent.
func (e *Engine) requestsByPolicy() bool {
	return e.cfg.Profile != nil && e.cfg.Profile.Requests != nil
}

// AcceptRequest accepts a message request. An accepted chat is left alone.
func (e *Engine) AcceptRequest(ctx context.Context, chatID string) error {
	chat, found, err := e.st.Chat(ctx, chatID)
	if err != nil {
		return err
	}
	if e.requestsByPolicy() {
		if !found {
			return ErrUnknownChat
		} else if !chat.Request {
			return nil
		}
		if err = e.st.SetRequest(ctx, chatID, false); err != nil {
			return fmt.Errorf("accept request: %w", err)
		}
		e.sink(localmatrix.Event{Type: "chat", ChatID: chatID})
		return nil
	}
	err = e.queueRequestEvent(ctx, chat, chatID, event.BeeperAcceptMessageRequest,
		&event.BeeperAcceptMessageRequestEventContent{})
	if err != nil {
		return fmt.Errorf("accept request: %w", err)
	}
	return nil
}

// adoptRequests marks the requests stored before chats recorded it. The bridge
// does not tell again what it already has.
func (e *Engine) adoptRequests(ctx context.Context) error {
	_, err := e.db.Exec(ctx, `
		UPDATE um_chat SET request = true
		WHERE NOT request AND id IN (SELECT mxid FROM portal WHERE message_request AND mxid IS NOT NULL)
	`)
	if err != nil {
		return fmt.Errorf("read stored requests: %w", err)
	}
	return nil
}

// DeleteRequest deletes a message request, on the network and here.
func (e *Engine) DeleteRequest(ctx context.Context, chatID string) error {
	chat, found, err := e.st.Chat(ctx, chatID)
	if err != nil {
		return err
	} else if found && !chat.Request {
		return ErrNotRequest
	}
	if e.requestsByPolicy() {
		if !found {
			return ErrUnknownChat
		}
		err = e.dropPortal(ctx, chatID)
	} else {
		err = e.queueRequestEvent(ctx, chat, chatID, event.BeeperDeleteChat, &event.BeeperChatDeleteEventContent{})
		// Deleted on another device, a request is left only here.
		if err != nil && chat.Request && errors.Is(err, ErrUnknownChat) {
			err = nil
		}
	}
	if err != nil {
		return fmt.Errorf("delete request: %w", err)
	}
	// The network has deleted it, so finish even if the caller gives up.
	ctx = context.WithoutCancel(ctx)
	paths, err := e.st.DeleteChat(ctx, chatID)
	if err != nil {
		return fmt.Errorf("delete chat: %w", err)
	}
	e.removeFiles(paths)
	// The bridge's own room deletion keeps everything.
	if err = e.matrix().ForgetRoom(ctx, id.RoomID(chatID)); err != nil {
		return fmt.Errorf("forget room: %w", err)
	}
	e.sink(localmatrix.Event{Type: "chat", ChatID: chatID})
	return nil
}

// dropPortal makes the bridge forget a chat, as it does when the network deletes
// one, without telling the network. The next message from them makes it anew.
func (e *Engine) dropPortal(ctx context.Context, chatID string) error {
	br, err := e.bridge()
	if err != nil {
		return err
	}
	portal, err := br.GetPortalByMXID(ctx, id.RoomID(chatID))
	if err != nil {
		return fmt.Errorf("find chat: %w", err)
	} else if portal == nil {
		return nil
	}
	return portal.Delete(context.WithoutCancel(ctx))
}

// queueRequestEvent hands the bridge something the owner did with a chat and
// waits until it is done.
func (e *Engine) queueRequestEvent(ctx context.Context, chat store.Chat, chatID string, eventType event.Type, content any) error {
	portal, err := e.portal(ctx, chatID)
	if err != nil {
		return err
	}
	if !chat.Request {
		return nil
	}
	// No Timestamp: before handling an event the bridge marks what is older than
	// it as read, which would tell the sender that the request was seen.
	result := portal.Bridge.QueueMatrixEvent(ctx, &event.Event{
		ID:      id.EventID("$" + rand.Text()),
		Type:    eventType,
		Sender:  owner,
		RoomID:  id.RoomID(chatID),
		Content: event.Content{Parsed: content},
	})
	switch {
	case result.Success && !result.Queued:
		return nil
	case result.Error != nil:
		return result.Error
	default:
		return errors.New("the network did not handle it")
	}
}

// muted returns the chats the network says are muted now.
func (e *Engine) muted(ctx context.Context) (map[string]bool, error) {
	rows, err := e.db.Query(ctx, `
		SELECT portal.mxid FROM user_portal
		JOIN portal ON portal.bridge_id = user_portal.bridge_id
			AND portal.id = user_portal.portal_id AND portal.receiver = user_portal.portal_receiver
		WHERE user_portal.muted_until > $1 AND portal.mxid IS NOT NULL
	`, e.now().UnixMilli())
	ids, err := dbutil.NewRowIterWithError(rows, dbutil.ScanSingleColumn[string], err).AsList()
	if err != nil {
		return nil, fmt.Errorf("read muted chats: %w", err)
	}
	muted := make(map[string]bool, len(ids))
	for _, chatID := range ids {
		muted[chatID] = true
	}
	return muted, nil
}

// encrypted returns the chats that are end-to-end encrypted now. A chat whose
// kind is not known is not among them.
func (e *Engine) encrypted(ctx context.Context) (map[string]bool, error) {
	type chat struct {
		id, portal string
		kind       table.ThreadType
	}
	rows, err := e.db.Query(ctx, `
		SELECT mxid, id, COALESCE(json_extract(metadata, '$.thread_type'), 0) FROM portal WHERE mxid IS NOT NULL
	`)
	chats, err := dbutil.NewRowIterWithError(rows, func(row dbutil.Scannable) (c chat, err error) {
		return c, row.Scan(&c.id, &c.portal, &c.kind)
	}, err).AsList()
	if err != nil {
		return nil, fmt.Errorf("read encrypted chats: %w", err)
	}
	encrypted := make(map[string]bool, len(chats))
	for _, c := range chats {
		if e.cfg.Profile != nil && e.cfg.Profile.Encrypted != nil {
			encrypted[c.id] = e.cfg.Profile.Encrypted(networkid.PortalID(c.portal))
		} else {
			encrypted[c.id] = c.kind.IsWhatsApp()
		}
	}
	return encrypted, nil
}
