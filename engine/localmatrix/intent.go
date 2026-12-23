package localmatrix

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"database/sql"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"os"
	"strings"
	"time"

	"maunium.net/go/mautrix"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"

	"pigeon/engine/sealed"
	"pigeon/engine/store"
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
			// A message decrypted late arrives as an edit of its notice.
			decrypted := false
			if media := i.c.mediaOf(ctx, eventType, partID(extra), message.NewContent); media != nil {
				if err := i.c.st.AddMedia(ctx, string(target), *media); err != nil {
					return nil, fmt.Errorf("add media: %w", err)
				}
				decrypted = old.Media == nil
			}
			// The text and the mark are one write.
			edit := i.c.st.EditMessage
			if !decrypted && !old.Unsent && old.Body != message.NewContent.Body {
				edit = i.c.st.EditMessageMarked
			}
			if err := edit(ctx, string(target), message.NewContent.Body); err != nil {
				return nil, fmt.Errorf("edit message: %w", err)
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

// SetAvatarURL records which picture the network gave this person, so it can be read again when the network
// answers nothing about them. A picture it replaces is dropped unless another person has it.
func (i *intent) SetAvatarURL(ctx context.Context, uri id.ContentURIString) error {
	if !strings.HasPrefix(string(uri), avatarURIPrefix) {
		uri = ""
	}
	return i.c.db.DoTxn(ctx, nil, func(ctx context.Context) error {
		var old string
		err := i.c.db.QueryRow(ctx, "SELECT avatar_uri FROM um_mx_profile WHERE user_id = $1", i.mxid).Scan(&old)
		if err != nil && !errors.Is(err, sql.ErrNoRows) {
			return err
		}
		if _, err = i.c.db.Exec(ctx, `
			INSERT INTO um_mx_profile (user_id, name, avatar_uri) VALUES ($1, '', $2)
			ON CONFLICT (user_id) DO UPDATE SET avatar_uri = excluded.avatar_uri
		`, i.mxid, string(uri)); err != nil {
			return err
		}
		if old == "" || old == string(uri) {
			return nil
		}
		_, err = i.c.db.Exec(ctx, `
			DELETE FROM um_mx_avatar WHERE uri = $1 AND NOT EXISTS (SELECT 1 FROM um_mx_profile WHERE avatar_uri = $1)
		`, old)
		return err
	})
}
func (i *intent) SetExtraProfileMeta(context.Context, any) error { return nil }
func (i *intent) SetProfile(context.Context, any) error          { return nil }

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
	data, err := i.c.Files.ReadFile(path)
	if err != nil {
		return nil, fmt.Errorf("read the file being sent: %w", withoutPath(err))
	}
	return data, nil
}

// DownloadMediaToFile is DownloadMedia for a caller that needs a real file. It
// gets the content in one that has no name and is gone when the callback returns.
func (i *intent) DownloadMediaToFile(_ context.Context, uri id.ContentURIString, _ *event.EncryptedFileInfo, writable bool, callback func(*os.File) error) error {
	if writable {
		return errNotSupported
	}
	path, err := i.c.outgoingFile(uri)
	if err != nil {
		return err
	}
	source, err := i.c.Files.Open(path)
	if err != nil {
		return fmt.Errorf("read the file being sent: %w", withoutPath(err))
	}
	defer source.Close()
	file, err := sealed.Scratch(i.c.MediaDir, source.Size())
	if err != nil {
		return fmt.Errorf("make room for the file being sent: %w", withoutPath(err))
	}
	defer file.Close()
	if _, err = io.Copy(file, source); err == nil {
		_, err = file.Seek(0, io.SeekStart)
	}
	if err != nil {
		return fmt.Errorf("read the file being sent: %w", withoutPath(err))
	}
	return callback(file)
}

// UploadMedia stores nothing for an attachment: the engine keeps received and sent files itself, in its
// media directory, and an attachment here is only a reference. A picture of a person (no room) is kept
// under a URI of its own, for SetAvatarURL to record.
func (i *intent) UploadMedia(ctx context.Context, roomID id.RoomID, data []byte, _, _ string) (id.ContentURIString, *event.EncryptedFileInfo, error) {
	if roomID != "" || len(data) == 0 || len(data) > maxAvatarBytes || i.c.db == nil {
		return placeholderURI, nil, nil
	}
	sum := sha256.Sum256(data)
	uri := id.ContentURIString(avatarURIPrefix + hex.EncodeToString(sum[:]))
	if _, err := i.c.db.Exec(ctx, "INSERT OR IGNORE INTO um_mx_avatar (uri, data) VALUES ($1, $2)", string(uri), data); err != nil {
		// Not kept: the person simply has no stored picture.
		i.c.log.Err(err).Msg("Failed to keep a profile picture")
		return placeholderURI, nil, nil
	}
	return uri, nil, nil
}

// UploadMediaStream does not call cb, so the media is never downloaded.
func (i *intent) UploadMediaStream(context.Context, id.RoomID, int64, bool, bridgev2.FileStreamCallback) (id.ContentURIString, *event.EncryptedFileInfo, error) {
	return placeholderURI, nil, nil
}
