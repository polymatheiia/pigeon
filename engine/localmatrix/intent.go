package localmatrix

import (
	"context"
	"crypto/rand"
	"errors"
	"fmt"
	"os"
	"time"

	"maunium.net/go/mautrix"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"

	"unifiedmessenger/engine/store"
)

// intent acts as one user: the owner, a ghost or the bridge bot.
type intent struct {
	c            *Connector
	mxid         id.UserID
	doublePuppet bool
}

var errNotSupported = errors.New("not supported by the local matrix connector")

func (i *intent) GetMXID() id.UserID   { return i.mxid }
func (i *intent) IsDoublePuppet() bool { return i.doublePuppet }

func randomEventID() id.EventID {
	return id.EventID("$" + rand.Text())
}

func (i *intent) SendMessage(ctx context.Context, roomID id.RoomID, eventType event.Type, content *event.Content, extra *bridgev2.MatrixSendExtra) (*mautrix.RespSendEvent, error) {
	resp := &mautrix.RespSendEvent{EventID: randomEventID()}
	switch eventType {
	case event.EventReaction:
		var timestampMS int64
		if extra != nil && !extra.Timestamp.IsZero() {
			timestampMS = extra.Timestamp.UnixMilli()
		}
		if err := i.c.storeReaction(ctx, roomID, resp.EventID, i.mxid, content.Parsed, timestampMS, true); err != nil {
			return nil, err
		}
	case event.EventRedaction:
		redaction, ok := content.Parsed.(*event.RedactionEventContent)
		if !ok {
			return nil, fmt.Errorf("redaction without redaction content")
		}
		if reaction, found, err := i.c.st.RemoveReaction(ctx, string(redaction.Redacts)); err != nil {
			return nil, fmt.Errorf("remove reaction: %w", err)
		} else if found {
			i.c.sink(Event{Type: "reaction", ChatID: reaction.ChatID, MessageID: reaction.MessageID})
			return resp, nil
		}
		var paths []string
		var err error
		if redaction.Reason == disappearedReason {
			// A message that ran out of time is gone with no line, as in the app.
			paths, err = i.c.st.DeleteMessage(ctx, string(redaction.Redacts))
		} else {
			paths, err = i.c.unsend(ctx, string(redaction.Redacts))
		}
		if err != nil {
			return nil, fmt.Errorf("delete message: %w", err)
		}
		// The message is gone either way.
		if err = store.RemoveFiles(paths); err != nil {
			i.c.log.Err(err).Msg("Failed to remove the file of a removed message")
		}
		i.c.sink(Event{Type: "message", ChatID: string(roomID), MessageID: string(redaction.Redacts)})
	case event.EventMessage, event.EventSticker:
		message := content.AsMessage()
		if target := message.RelatesTo.GetReplaceID(); target != "" && message.NewContent != nil {
			old, _, err := i.c.st.Message(ctx, string(target))
			if err != nil {
				return nil, fmt.Errorf("read message: %w", err)
			}
			if err := i.c.st.EditMessage(ctx, string(target), message.NewContent.Body); err != nil {
				return nil, fmt.Errorf("edit message: %w", err)
			}
			// A message decrypted late arrives as an edit of its notice.
			decrypted := false
			if media := i.c.mediaOf(ctx, eventType, partID(extra), message.NewContent); media != nil {
				if err := i.c.st.AddMedia(ctx, string(target), *media); err != nil {
					return nil, fmt.Errorf("add media: %w", err)
				}
				decrypted = old.Media == nil
			}
			if !decrypted && !old.Unsent && old.Body != message.NewContent.Body {
				if err := i.c.st.MarkEdited(ctx, string(target)); err != nil {
					return nil, fmt.Errorf("mark edited: %w", err)
				}
			}
			i.c.sink(Event{Type: "message", ChatID: string(roomID), MessageID: string(target)})
			return resp, nil
		}
		var timestampMS int64
		if extra != nil {
			if meta := extra.MessageMeta; meta != nil && meta.ID != "" {
				resp.EventID = i.c.GenerateDeterministicEventID(roomID, meta.Room, meta.ID, meta.PartID)
			}
			if !extra.Timestamp.IsZero() {
				timestampMS = extra.Timestamp.UnixMilli()
			}
		}
		if err := i.c.storeMessage(ctx, roomID, resp.EventID, i.mxid, eventType, partID(extra), message, content.Raw, timestampMS, true); err != nil {
			return nil, err
		}
	}
	return resp, nil
}

func (i *intent) SendState(ctx context.Context, roomID id.RoomID, eventType event.Type, stateKey string, content *event.Content, _ time.Time) (*mautrix.RespSendEvent, error) {
	if err := i.c.putState(ctx, roomID, eventType, stateKey, content); err != nil {
		return nil, err
	}
	if eventType == event.StateRoomName || eventType == event.StateBridge {
		if err := i.c.syncChat(ctx, roomID); err != nil {
			return nil, err
		}
	}
	return &mautrix.RespSendEvent{EventID: randomEventID()}, nil
}

func (i *intent) CreateRoom(ctx context.Context, req *mautrix.ReqCreateRoom) (id.RoomID, error) {
	roomID := req.BeeperLocalRoomID
	if roomID == "" {
		roomID = id.RoomID("!" + rand.Text() + ":" + serverName)
	}
	err := i.c.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		spaceType, _ := req.CreationContent["type"].(event.RoomType)
		_, err := i.c.db.Exec(ctx, `
			INSERT INTO um_mx_room (id, is_group, is_space) VALUES ($1, $2, $3)
			ON CONFLICT (id) DO UPDATE SET is_group = excluded.is_group, is_space = excluded.is_space
		`, roomID, !req.IsDirect, spaceType == event.RoomTypeSpace)
		if err != nil {
			return err
		}
		join := &event.Content{Parsed: &event.MemberEventContent{Membership: event.MembershipJoin}}
		for _, userID := range append([]id.UserID{i.mxid}, req.Invite...) {
			if err = i.c.putState(ctx, roomID, event.StateMember, userID.String(), join); err != nil {
				return err
			}
		}
		if req.PowerLevelOverride != nil {
			err = i.c.putState(ctx, roomID, event.StatePowerLevels, "", &event.Content{Parsed: req.PowerLevelOverride})
			if err != nil {
				return err
			}
		}
		for _, evt := range req.InitialState {
			if err = i.c.putState(ctx, roomID, evt.Type, evt.GetStateKey(), &evt.Content); err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		return "", fmt.Errorf("store room: %w", err)
	}
	return roomID, i.c.syncChat(ctx, roomID)
}

// setMembership changes a member's state without losing their profile fields.
func (i *intent) setMembership(ctx context.Context, roomID id.RoomID, userID id.UserID, membership event.Membership) error {
	member, err := i.c.GetMemberInfo(ctx, roomID, userID)
	if err != nil {
		return err
	}
	if member == nil {
		member = &event.MemberEventContent{}
	} else if member.Membership == event.MembershipJoin || member.Membership == membership {
		return nil
	}
	member.Membership = membership
	return i.c.putState(ctx, roomID, event.StateMember, userID.String(), &event.Content{Parsed: member})
}

func (i *intent) EnsureJoined(ctx context.Context, roomID id.RoomID, _ ...bridgev2.EnsureJoinedParams) error {
	return i.setMembership(ctx, roomID, i.mxid, event.MembershipJoin)
}

func (i *intent) EnsureInvited(ctx context.Context, roomID id.RoomID, userID id.UserID) error {
	return i.setMembership(ctx, roomID, userID, event.MembershipInvite)
}

// DeleteRoom keeps the chat: what was received stays readable.
func (i *intent) DeleteRoom(context.Context, id.RoomID, bool) error { return nil }

func (i *intent) SetDisplayName(ctx context.Context, name string) error {
	_, err := i.c.db.Exec(ctx, `
		INSERT INTO um_mx_profile (user_id, name) VALUES ($1, $2)
		ON CONFLICT (user_id) DO UPDATE SET name = excluded.name
	`, i.mxid, name)
	return err
}

func (i *intent) SetAvatarURL(context.Context, id.ContentURIString) error { return nil }
func (i *intent) SetExtraProfileMeta(context.Context, any) error          { return nil }
func (i *intent) SetProfile(context.Context, any) error                   { return nil }

// MarkRead records the owner reading on another device. Other people's
// receipts are not kept in this milestone.
func (i *intent) MarkRead(ctx context.Context, roomID id.RoomID, eventID id.EventID, _ time.Time) error {
	if !i.doublePuppet || i.mxid != i.c.me {
		return nil
	}
	return i.c.markReadUpTo(ctx, roomID, eventID)
}

func (i *intent) MarkUnread(context.Context, id.RoomID, bool) error { return nil }
func (i *intent) MarkTyping(context.Context, id.RoomID, bridgev2.TypingType, time.Duration) error {
	return nil
}
func (i *intent) TagRoom(context.Context, id.RoomID, event.RoomTag, bool) error { return nil }
func (i *intent) MuteRoom(context.Context, id.RoomID, time.Time) error          { return nil }

func (i *intent) GetEvent(context.Context, id.RoomID, id.EventID) (*event.Event, error) {
	return nil, errNotSupported
}

// DownloadMedia reads a file we are sending. Nothing else is here to read.
func (i *intent) DownloadMedia(_ context.Context, uri id.ContentURIString, _ *event.EncryptedFileInfo) ([]byte, error) {
	path, err := i.c.outgoingFile(uri)
	if err != nil {
		return nil, err
	}
	data, err := os.ReadFile(path)
	if err != nil {
		return nil, fmt.Errorf("read the file being sent: %w", errors.Unwrap(err))
	}
	return data, nil
}

// DownloadMediaToFile is DownloadMedia without the copy in memory. It does not
// hand out the file for writing: it is the only copy of what is being sent.
func (i *intent) DownloadMediaToFile(_ context.Context, uri id.ContentURIString, _ *event.EncryptedFileInfo, writable bool, callback func(*os.File) error) error {
	if writable {
		return errNotSupported
	}
	path, err := i.c.outgoingFile(uri)
	if err != nil {
		return err
	}
	file, err := os.Open(path)
	if err != nil {
		return fmt.Errorf("read the file being sent: %w", errors.Unwrap(err))
	}
	defer file.Close()
	return callback(file)
}

// UploadMedia stores nothing: the engine keeps received and sent files itself,
// in its media directory, and an attachment here is only a reference.
func (i *intent) UploadMedia(context.Context, id.RoomID, []byte, string, string) (id.ContentURIString, *event.EncryptedFileInfo, error) {
	return placeholderURI, nil, nil
}

// UploadMediaStream does not call cb, so the media is never downloaded.
func (i *intent) UploadMediaStream(context.Context, id.RoomID, int64, bool, bridgev2.FileStreamCallback) (id.ContentURIString, *event.EncryptedFileInfo, error) {
	return placeholderURI, nil, nil
}
