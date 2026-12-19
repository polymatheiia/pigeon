package localmatrix

import (
	"context"
	"errors"
	"io"
	"path/filepath"
	"strconv"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/metaid"
	"maunium.net/go/mautrix"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/bridgev2/status"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"

	"unifiedmessenger/engine/store"
)

const me = id.UserID("@me:local")

var portalKey = networkid.PortalKey{ID: "c1", Receiver: "login1"}

type fixture struct {
	c      *Connector
	st     *store.Store
	events []Event
	close  func()
}

func open(t *testing.T, path string) *fixture {
	t.Helper()
	ctx := context.Background()
	db, err := store.OpenDB(path, make([]byte, 32))
	require.NoError(t, err)
	st, err := store.Open(ctx, db)
	require.NoError(t, err)
	f := &fixture{st: st}
	f.c = New(st, me, func(e Event) { f.events = append(f.events, e) })
	require.NoError(t, f.c.Start(ctx))
	closed := false
	f.close = func() {
		if !closed {
			closed = true
			require.NoError(t, db.Close())
		}
	}
	t.Cleanup(f.close)
	return f
}

func setup(t *testing.T) *fixture {
	return open(t, filepath.Join(t.TempDir(), "db"))
}

func (f *fixture) room(t *testing.T) id.RoomID {
	t.Helper()
	roomID, err := f.c.BotIntent().CreateRoom(context.Background(), &mautrix.ReqCreateRoom{
		IsDirect:          true,
		BeeperLocalRoomID: f.c.GenerateDeterministicRoomID(portalKey),
	})
	require.NoError(t, err)
	return roomID
}

func (f *fixture) messages(t *testing.T, roomID id.RoomID) []store.Message {
	t.Helper()
	messages, err := f.st.Messages(context.Background(), string(roomID), 1<<62, "", 100)
	require.NoError(t, err)
	return messages
}

func (f *fixture) chats(t *testing.T) []store.Chat {
	t.Helper()
	chats, err := f.st.Chats(context.Background())
	require.NoError(t, err)
	return chats
}

func textContent(body string) *event.Content {
	return &event.Content{Parsed: &event.MessageEventContent{MsgType: event.MsgText, Body: body}}
}

func send(t *testing.T, intent bridgev2.MatrixAPI, roomID id.RoomID, content *event.Content, extra *bridgev2.MatrixSendExtra) id.EventID {
	t.Helper()
	eventType := event.EventMessage
	if _, ok := content.Parsed.(*event.RedactionEventContent); ok {
		eventType = event.EventRedaction
	}
	resp, err := intent.SendMessage(context.Background(), roomID, eventType, content, extra)
	require.NoError(t, err)
	return resp.EventID
}

func TestInterfaces(t *testing.T) {
	var _ bridgev2.MatrixConnector = (*Connector)(nil)
	var _ bridgev2.MatrixAPI = (*intent)(nil)
}

func TestSendEditRedact(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	ghost := f.c.GhostIntent("42")

	first := send(t, ghost, roomID, textContent("a"), nil)
	edit := &event.MessageEventContent{MsgType: event.MsgText, Body: "b"}
	edit.SetEdit(first)
	send(t, ghost, roomID, &event.Content{Parsed: edit}, nil)

	messages := f.messages(t, roomID)
	require.Len(t, messages, 1)
	require.Equal(t, "b", messages[0].Body)
	require.Equal(t, "b", f.chats(t)[0].Preview)
	require.Contains(t, f.events, Event{Type: "message", ChatID: string(roomID), MessageID: string(first)})

	send(t, ghost, roomID, &event.Content{Parsed: &event.RedactionEventContent{Redacts: first}}, nil)
	require.Empty(t, f.messages(t, roomID))
	require.Empty(t, f.chats(t)[0].Preview)
}

func TestRedeliveryOverwrites(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	extra := &bridgev2.MatrixSendExtra{MessageMeta: &database.Message{ID: "m1", Room: portalKey}}

	first := send(t, f.c.GhostIntent("42"), roomID, textContent("hi"), extra)
	second := send(t, f.c.GhostIntent("42"), roomID, textContent("hi"), extra)

	require.Equal(t, f.c.GenerateDeterministicEventID(roomID, portalKey, "m1", ""), first)
	require.Equal(t, first, second)
	require.Len(t, f.messages(t, roomID), 1)
}

func TestDeterministicIDs(t *testing.T) {
	c := New(nil, me, nil)
	other := networkid.PortalKey{ID: "c1", Receiver: "login2"}
	room := c.GenerateDeterministicRoomID(portalKey)
	require.Equal(t, room, c.GenerateDeterministicRoomID(portalKey))
	require.NotEqual(t, room, c.GenerateDeterministicRoomID(other))
	eventID := c.GenerateDeterministicEventID(room, portalKey, "m1", "")
	require.NotEqual(t, eventID, c.GenerateDeterministicEventID(room, portalKey, "m1", "p2"))
	require.NotEqual(t, eventID, c.GenerateDeterministicEventID(room, portalKey, "m2", ""))
}

func TestBatchSendTwiceStoresOnce(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	sender := f.c.GhostIntent("42").GetMXID()
	batch := &mautrix.ReqBeeperBatchSend{}
	for i, messageID := range []networkid.MessageID{"m1", "m2"} {
		batch.Events = append(batch.Events, &event.Event{
			ID:        f.c.GenerateDeterministicEventID(roomID, portalKey, messageID, ""),
			Sender:    sender,
			Type:      event.EventMessage,
			Timestamp: int64(100 + i),
			Content:   *textContent(string(messageID)),
		})
	}
	for range 2 {
		resp, err := f.c.BatchSend(context.Background(), roomID, batch, nil)
		require.NoError(t, err)
		require.Len(t, resp.EventIDs, 2)
	}
	messages := f.messages(t, roomID)
	require.Len(t, messages, 2)
	require.Equal(t, int64(100), messages[0].TimestampMS)
	require.Equal(t, "m2", messages[1].Body)
}

func TestFromMe(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	own, token, err := f.c.NewUserIntent(context.Background(), me, "token")
	require.NoError(t, err)
	require.Equal(t, "token", token)
	require.Equal(t, me, own.GetMXID())
	ghost := f.c.GhostIntent("42")
	require.NoError(t, ghost.SetDisplayName(context.Background(), "Bob"))

	mine := send(t, own, roomID, textContent("mine"), nil)
	theirs := send(t, ghost, roomID, textContent("theirs"), nil)

	byID := map[string]store.Message{}
	for _, m := range f.messages(t, roomID) {
		byID[m.ID] = m
	}
	require.True(t, byID[string(mine)].FromMe)
	require.False(t, byID[string(theirs)].FromMe)
	require.Equal(t, "Bob", byID[string(theirs)].SenderName)
}

func TestGhostMXIDRoundTrip(t *testing.T) {
	c := New(nil, me, nil)
	mxid := c.FormatGhostMXID("ab:C/42")
	userID, ok := c.ParseGhostMXID(mxid)
	require.True(t, ok)
	require.Equal(t, networkid.UserID("ab:C/42"), userID)
	require.Equal(t, mxid, c.GhostIntent("ab:C/42").GetMXID())
	for _, notGhost := range []id.UserID{me, c.BotIntent().GetMXID(), "@um_42:elsewhere"} {
		_, ok = c.ParseGhostMXID(notGhost)
		require.False(t, ok, notGhost)
	}
}

func TestCreateRoomListsChat(t *testing.T) {
	ctx := context.Background()
	f := setup(t)
	bridgeInfo := &event.BridgeEventContent{
		Protocol: event.BridgeInfoSection{ID: "facebook"},
		Channel:  event.BridgeInfoSection{ID: "c1", Receiver: "login1"},
	}
	roomID, err := f.c.BotIntent().CreateRoom(ctx, &mautrix.ReqCreateRoom{
		BeeperLocalRoomID: f.c.GenerateDeterministicRoomID(portalKey),
		InitialState: []*event.Event{
			{Type: event.StateRoomName, Content: event.Content{Parsed: &event.RoomNameEventContent{Name: "Friends"}}},
			{Type: event.StateBridge, Content: event.Content{Parsed: bridgeInfo}},
		},
	})
	require.NoError(t, err)
	_, err = f.c.BotIntent().CreateRoom(ctx, &mautrix.ReqCreateRoom{
		CreationContent: map[string]any{"type": event.RoomTypeSpace},
	})
	require.NoError(t, err)

	require.Equal(t, []store.Chat{{
		ID: string(roomID), Name: "Friends", Network: "facebook", AccountID: "login1", IsGroup: true,
	}}, f.chats(t))
	require.Contains(t, f.events, Event{Type: "chat", ChatID: string(roomID)})

	_, err = f.c.BotIntent().SendState(ctx, roomID, event.StateRoomName, "",
		&event.Content{Parsed: &event.RoomNameEventContent{Name: "Old friends"}}, time.Time{})
	require.NoError(t, err)
	require.Equal(t, "Old friends", f.chats(t)[0].Name)
}

func TestRoomStateSurvivesReopen(t *testing.T) {
	ctx := context.Background()
	path := filepath.Join(t.TempDir(), "db")
	f := open(t, path)
	ghost := f.c.FormatGhostMXID("42")
	ghostKey := ghost.String()
	levels := &event.PowerLevelsEventContent{Users: map[id.UserID]int{ghost: 50}}
	roomID, err := f.c.BotIntent().CreateRoom(ctx, &mautrix.ReqCreateRoom{
		Invite:             []id.UserID{me},
		PowerLevelOverride: levels,
		InitialState: []*event.Event{{
			Type: event.StateMember, StateKey: &ghostKey,
			Content: event.Content{Parsed: &event.MemberEventContent{Membership: event.MembershipJoin, Displayname: "Bob"}},
		}},
	})
	require.NoError(t, err)
	f.close()

	f = open(t, path)
	members, err := f.c.GetMembers(ctx, roomID)
	require.NoError(t, err)
	require.Len(t, members, 3) // bot, me, ghost
	require.Equal(t, event.MembershipJoin, members[me].Membership)
	require.Equal(t, "Bob", members[ghost].Displayname)
	member, err := f.c.GetMemberInfo(ctx, roomID, ghost)
	require.NoError(t, err)
	require.Equal(t, "Bob", member.Displayname)
	stranger, err := f.c.GetMemberInfo(ctx, roomID, "@nobody:local")
	require.NoError(t, err)
	require.Nil(t, stranger)
	stored, err := f.c.GetPowerLevels(ctx, roomID)
	require.NoError(t, err)
	require.Equal(t, 50, stored.GetUserLevel(ghost))
}

func TestEnsureJoinedKeepsMemberName(t *testing.T) {
	ctx := context.Background()
	f := setup(t)
	roomID := f.room(t)
	ghost := f.c.GhostIntent("42")

	require.NoError(t, f.c.BotIntent().EnsureInvited(ctx, roomID, ghost.GetMXID()))
	member, err := f.c.GetMemberInfo(ctx, roomID, ghost.GetMXID())
	require.NoError(t, err)
	require.Equal(t, event.MembershipInvite, member.Membership)

	require.NoError(t, ghost.EnsureJoined(ctx, roomID))
	member, err = f.c.GetMemberInfo(ctx, roomID, ghost.GetMXID())
	require.NoError(t, err)
	require.Equal(t, event.MembershipJoin, member.Membership)

	_, err = ghost.SendState(ctx, roomID, event.StateMember, ghost.GetMXID().String(), &event.Content{
		Parsed: &event.MemberEventContent{Membership: event.MembershipJoin, Displayname: "Bob"},
	}, time.Time{})
	require.NoError(t, err)
	require.NoError(t, ghost.EnsureJoined(ctx, roomID))
	require.NoError(t, f.c.BotIntent().EnsureInvited(ctx, roomID, ghost.GetMXID()))
	member, err = f.c.GetMemberInfo(ctx, roomID, ghost.GetMXID())
	require.NoError(t, err)
	require.Equal(t, event.MembershipJoin, member.Membership)
	require.Equal(t, "Bob", member.Displayname)
}

func TestSendMessageStatus(t *testing.T) {
	for _, tc := range []struct {
		name   string
		status bridgev2.MessageStatus
		want   string
	}{
		{"success", bridgev2.MessageStatus{Status: event.MessageStatusSuccess}, "sent"},
		{"certain failure", bridgev2.MessageStatus{Status: event.MessageStatusFail, IsCertain: true}, "failed"},
		{"uncertain failure", bridgev2.MessageStatus{Status: event.MessageStatusRetriable}, "unknown"},
		{"still pending", bridgev2.MessageStatus{Status: event.MessageStatusPending}, "pending"},
	} {
		t.Run(tc.name, func(t *testing.T) {
			ctx := context.Background()
			f := setup(t)
			_, err := f.st.UpsertMessage(ctx, store.Message{ID: "e1", ChatID: "r1", Status: "pending"})
			require.NoError(t, err)
			f.c.SendMessageStatus(ctx, &tc.status, &bridgev2.MessageStatusEventInfo{
				RoomID: "r1", SourceEventID: "e1", EventType: event.EventMessage,
			})
			require.Equal(t, tc.want, f.messages(t, "r1")[0].Status)
			if tc.want == "pending" {
				require.Empty(t, f.events)
			} else {
				require.Equal(t, []Event{{Type: "send_status", ChatID: "r1", MessageID: "e1", Status: tc.want}}, f.events)
			}
		})
	}
}

func TestBridgeStatus(t *testing.T) {
	f := setup(t)
	require.NoError(t, f.c.SendBridgeStatus(context.Background(), &status.BridgeState{
		StateEvent: status.StateBadCredentials, Error: "logged-out",
	}))
	require.Equal(t, []Event{{Type: "state", Status: "BAD_CREDENTIALS", Detail: "logged-out"}}, f.events)
}

func TestUploadStoresNothing(t *testing.T) {
	ctx := context.Background()
	bot := New(nil, me, nil).BotIntent()
	uri, file, err := bot.UploadMedia(ctx, "r", []byte("secret"), "a.txt", "text/plain")
	require.NoError(t, err)
	require.Nil(t, file)
	require.NotEmpty(t, uri)
	streamed, _, err := bot.UploadMediaStream(ctx, "r", 6, true, func(io.Writer) (*bridgev2.FileStreamResult, error) {
		t.Fatal("media must not be fetched")
		return nil, nil
	})
	require.NoError(t, err)
	require.Equal(t, uri, streamed)
}

// Stopping the bridge cancels the context the status arrives with.
func TestSendStatusStoredAfterCancel(t *testing.T) {
	f := setup(t)
	_, err := f.st.UpsertMessage(context.Background(), store.Message{ID: "e1", ChatID: "r1", Status: "pending"})
	require.NoError(t, err)
	ctx, cancel := context.WithCancel(context.Background())
	cancel()
	f.c.SendMessageStatus(ctx, &bridgev2.MessageStatus{Status: event.MessageStatusFail, IsCertain: true},
		&bridgev2.MessageStatusEventInfo{RoomID: "r1", SourceEventID: "e1", EventType: event.EventMessage})
	require.Equal(t, "failed", f.messages(t, "r1")[0].Status)
}

func (f *fixture) chat(t *testing.T, roomID id.RoomID) store.Chat {
	t.Helper()
	chat, found, err := f.st.Chat(context.Background(), string(roomID))
	require.NoError(t, err)
	require.True(t, found)
	return chat
}

// notifies lists the Notify flag of every emitted message event.
func (f *fixture) notifies() (flags []bool) {
	for _, e := range f.events {
		if e.Type == "message" {
			flags = append(flags, e.Notify)
		}
	}
	return
}

func (f *fixture) reads() (n int) {
	for _, e := range f.events {
		if e.Type == "read" {
			n++
		}
	}
	return
}

func (f *fixture) ownIntent(t *testing.T) bridgev2.MatrixAPI {
	t.Helper()
	own, _, err := f.c.NewUserIntent(context.Background(), me, "")
	require.NoError(t, err)
	return own
}

// batch is a page with one message from the ghost, numbered n.
func (f *fixture) batch(roomID id.RoomID, n int) *mautrix.ReqBeeperBatchSend {
	messageID := networkid.MessageID("m" + strconv.Itoa(n))
	return &mautrix.ReqBeeperBatchSend{Events: []*event.Event{{
		ID:        f.c.GenerateDeterministicEventID(roomID, portalKey, messageID, ""),
		Sender:    f.c.GhostIntent("42").GetMXID(),
		Type:      event.EventMessage,
		Timestamp: int64(100 + n),
		Content:   *textContent(string(messageID)),
	}}}
}

func (f *fixture) batchSend(t *testing.T, roomID id.RoomID, batch *mautrix.ReqBeeperBatchSend) {
	t.Helper()
	_, err := f.c.BatchSend(context.Background(), roomID, batch, nil)
	require.NoError(t, err)
}

func TestIncomingMessageNotifies(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	send(t, f.c.GhostIntent("42"), roomID, textContent("hi"), nil)
	require.True(t, f.chat(t, roomID).Unread)
	require.Equal(t, []bool{true}, f.notifies())
}

func TestOwnAndEditedMessagesDoNotNotify(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	ghost := f.c.GhostIntent("42")
	send(t, f.ownIntent(t), roomID, textContent("mine"), nil)
	require.False(t, f.chat(t, roomID).Unread)

	first := send(t, ghost, roomID, textContent("a"), nil)
	_, err := f.st.SetUnread(context.Background(), string(roomID), false)
	require.NoError(t, err)
	edit := &event.MessageEventContent{MsgType: event.MsgText, Body: "b"}
	edit.SetEdit(first)
	send(t, ghost, roomID, &event.Content{Parsed: edit}, nil)
	send(t, ghost, roomID, &event.Content{Parsed: &event.RedactionEventContent{Redacts: first}}, nil)

	require.False(t, f.chat(t, roomID).Unread)
	require.Equal(t, []bool{false, true, false, false}, f.notifies())
}

func TestRedeliveryDoesNotNotify(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	extra := &bridgev2.MatrixSendExtra{MessageMeta: &database.Message{ID: "m1", Room: portalKey}}
	send(t, f.c.GhostIntent("42"), roomID, textContent("hi"), extra)
	_, err := f.st.SetUnread(context.Background(), string(roomID), false)
	require.NoError(t, err)
	send(t, f.c.GhostIntent("42"), roomID, textContent("hi"), extra)
	require.False(t, f.chat(t, roomID).Unread)
	require.Equal(t, []bool{true, false}, f.notifies())
}

func TestOnlyANotifyingForwardBatchNotifies(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)

	history := f.batch(roomID, 1)
	history.SendNotification = true
	f.batchSend(t, roomID, history)
	quiet := f.batch(roomID, 2)
	quiet.Forward = true
	f.batchSend(t, roomID, quiet)
	require.False(t, f.chat(t, roomID).Unread)

	loud := f.batch(roomID, 3)
	loud.Forward, loud.SendNotification = true, true
	f.batchSend(t, roomID, loud)
	require.True(t, f.chat(t, roomID).Unread)
	require.Equal(t, []bool{false, false, true}, f.notifies())
}

func TestOwnReceiptClearsUnread(t *testing.T) {
	ctx := context.Background()
	f := setup(t)
	roomID := f.room(t)
	theirs := send(t, f.c.GhostIntent("42"), roomID, textContent("hi"), nil)
	own := f.ownIntent(t)

	require.NoError(t, own.MarkRead(ctx, roomID, theirs, time.Now()))
	require.False(t, f.chat(t, roomID).Unread)
	require.Contains(t, f.events, Event{Type: "read", ChatID: string(roomID)})

	require.NoError(t, own.MarkRead(ctx, roomID, theirs, time.Now()))
	require.Equal(t, 1, f.reads(), "nothing changed the second time")
}

func TestAnotherPersonsReceiptClearsNothing(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	ghost := f.c.GhostIntent("42")
	theirs := send(t, ghost, roomID, textContent("hi"), nil)
	require.NoError(t, ghost.MarkRead(context.Background(), roomID, theirs, time.Now()))
	require.True(t, f.chat(t, roomID).Unread)
	require.Zero(t, f.reads())
}

func TestAReadBatchStaysRead(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	send(t, f.c.GhostIntent("42"), roomID, textContent("hi"), nil)
	read := f.batch(roomID, 9_000_000_000_000_000)
	read.Forward, read.MarkReadBy = true, me
	f.batchSend(t, roomID, read)
	require.False(t, f.chat(t, roomID).Unread)
	require.Equal(t, []bool{true, false}, f.notifies())
	require.Equal(t, 1, f.reads())
}

func TestRequestFlagFollowsBridgeInfo(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	for _, request := range []bool{true, false} {
		_, err := f.c.BotIntent().SendState(context.Background(), roomID, event.StateBridge, "",
			&event.Content{Parsed: &event.BridgeEventContent{
				Protocol: event.BridgeInfoSection{ID: "facebook"},
				Channel:  event.BridgeInfoSection{ID: "c1", MessageRequest: request},
			}}, time.Time{})
		require.NoError(t, err)
		require.Equal(t, request, f.chat(t, roomID).Request)
	}
}

func TestForgetRoom(t *testing.T) {
	ctx := context.Background()
	f := setup(t)
	roomID := f.room(t)
	require.NoError(t, f.c.ForgetRoom(ctx, roomID))
	members, err := f.c.GetMembers(ctx, roomID)
	require.NoError(t, err)
	require.Empty(t, members)

	_, err = f.st.DeleteChat(ctx, string(roomID))
	require.NoError(t, err)
	_, err = f.c.BotIntent().SendState(ctx, roomID, event.StateRoomName, "",
		&event.Content{Parsed: &event.RoomNameEventContent{Name: "Late"}}, time.Time{})
	require.NoError(t, err)
	require.Empty(t, f.chats(t), "a forgotten room does not come back from a late state event")
}

func (f *fixture) uri(t *testing.T, mediaID networkid.MediaID) id.ContentURIString {
	t.Helper()
	uri, err := f.c.GenerateContentURI(context.Background(), mediaID)
	require.NoError(t, err)
	return uri
}

// received stores one message from the ghost and returns what was kept of its file.
func (f *fixture) received(t *testing.T, eventType event.Type, content *event.MessageEventContent) *store.Media {
	t.Helper()
	roomID := f.room(t)
	_, err := f.c.GhostIntent("42").SendMessage(context.Background(), roomID, eventType, &event.Content{Parsed: content}, nil)
	require.NoError(t, err)
	messages := f.messages(t, roomID)
	require.Len(t, messages, 1)
	return messages[0].Media
}

var testMediaID = networkid.MediaID{byte(metaid.DirectMediaTypeMetaV2), 0, 0xfb, 0xff, '/', 'a'}

func TestContentURIRoundTrip(t *testing.T) {
	ctx := context.Background()
	f := setup(t)

	uri := f.uri(t, testMediaID)
	require.Equal(t, id.ContentURIString("mxc://local/mBAD7_y9h"), uri)
	mediaID, err := f.c.ParseContentURI(ctx, uri)
	require.NoError(t, err)
	require.Equal(t, testMediaID, mediaID)

	for _, other := range []id.ContentURIString{
		"", placeholderURI, "mxc://local/m", "mxc://local/m!", "mxc://local/f00ff", "mxc://other/mBAD7_y9h",
	} {
		_, err = f.c.ParseContentURI(ctx, other)
		require.Error(t, err, "%q", other)
	}
}

func TestImageKeepsReference(t *testing.T) {
	f := setup(t)

	media := f.received(t, event.EventMessage, &event.MessageEventContent{
		MsgType:  event.MsgImage,
		Body:     "look",
		FileName: "a.jpg",
		URL:      f.uri(t, testMediaID),
		Info:     &event.FileInfo{MimeType: "image/jpeg", Size: 123},
	})

	require.Equal(t, &store.Media{Kind: "photo", Name: "a.jpg", MIME: "image/jpeg", Size: 123, Ref: testMediaID}, media)
}

func TestVideoAndFileKinds(t *testing.T) {
	for msgType, kind := range map[event.MessageType]string{event.MsgVideo: "video", event.MsgFile: "file"} {
		f := setup(t)

		media := f.received(t, event.EventMessage, &event.MessageEventContent{MsgType: msgType, Body: "a.bin", URL: f.uri(t, testMediaID)})

		require.Equal(t, &store.Media{Kind: kind, Name: "a.bin", Ref: testMediaID}, media)
	}
}

func TestVoiceKind(t *testing.T) {
	for kind, voice := range map[string]*event.MSC3245Voice{"voice": {}, "audio": nil} {
		f := setup(t)

		media := f.received(t, event.EventMessage, &event.MessageEventContent{
			MsgType:      event.MsgAudio,
			Body:         "a.mp4",
			URL:          f.uri(t, testMediaID),
			MSC3245Voice: voice,
		})

		require.NotNil(t, media)
		require.Equal(t, kind, media.Kind)
	}
}

// A sticker has no message type.
func TestStickerIsPhoto(t *testing.T) {
	f := setup(t)

	media := f.received(t, event.EventSticker, &event.MessageEventContent{Body: "sticker.png", URL: f.uri(t, testMediaID)})

	require.NotNil(t, media)
	require.Equal(t, "photo", media.Kind)
}

func TestEncryptedFileURLIsRead(t *testing.T) {
	f := setup(t)

	media := f.received(t, event.EventMessage, &event.MessageEventContent{
		MsgType: event.MsgImage,
		Body:    "a.jpg",
		File:    &event.EncryptedFileInfo{URL: f.uri(t, testMediaID)},
	})

	require.NotNil(t, media)
	require.Equal(t, []byte(testMediaID), media.Ref)
}

func TestHistoryKeepsReference(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	batch := f.batch(roomID, 1)
	batch.Events[0].Type = event.EventSticker
	batch.Events[0].Content = event.Content{Parsed: &event.MessageEventContent{Body: "sticker.png", URL: f.uri(t, testMediaID)}}

	f.batchSend(t, roomID, batch)

	media := f.messages(t, roomID)[0].Media
	require.NotNil(t, media)
	require.Equal(t, "photo", media.Kind)
	require.Equal(t, []byte(testMediaID), media.Ref)
}

func TestEditKeepsReference(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	ghost := f.c.GhostIntent("42")
	first := send(t, ghost, roomID, &event.Content{Parsed: &event.MessageEventContent{
		MsgType: event.MsgImage, Body: "a", FileName: "a.jpg", URL: f.uri(t, testMediaID),
	}}, nil)

	edit := &event.MessageEventContent{MsgType: event.MsgText, Body: "b"}
	edit.SetEdit(first)
	send(t, ghost, roomID, &event.Content{Parsed: edit}, nil)

	messages := f.messages(t, roomID)
	require.Len(t, messages, 1)
	require.Equal(t, "b", messages[0].Body)
	require.NotNil(t, messages[0].Media)
	require.Equal(t, []byte(testMediaID), messages[0].Media.Ref)
}

func TestPlaceholderHasNoMedia(t *testing.T) {
	f := setup(t)
	uri, _, err := f.c.GhostIntent("42").UploadMedia(context.Background(), "", []byte("x"), "a.jpg", "image/jpeg")
	require.NoError(t, err)

	media := f.received(t, event.EventMessage, &event.MessageEventContent{MsgType: event.MsgImage, Body: "a.jpg", URL: uri})

	require.Nil(t, media)
}

// partExtra says which part of a network message an event is, as bridgev2 does.
func partExtra(partID networkid.PartID) *bridgev2.MatrixSendExtra {
	return &bridgev2.MatrixSendExtra{MessageMeta: &database.Message{ID: "mid.1", PartID: partID, Room: portalKey}}
}

// photoPart is a message with a file that the network can fetch: a Messenger
// share's has the same kind of media ID as an attachment's.
func (f *fixture) photoPart(t *testing.T) *event.MessageEventContent {
	t.Helper()
	return &event.MessageEventContent{MsgType: event.MsgImage, Body: "a.jpg", URL: f.uri(t, testMediaID)}
}

func TestShareStaysLabel(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	ghost := f.c.GhostIntent("42")
	share := &event.Content{Parsed: f.photoPart(t)}

	first := send(t, ghost, roomID, share, partExtra("xma_attachment_0"))

	messages := f.messages(t, roomID)
	require.Len(t, messages, 1)
	require.Equal(t, "a.jpg", messages[0].Body)
	require.Nil(t, messages[0].Media)

	send(t, ghost, roomID, share, partExtra("xma_attachment_0"))
	edit := f.photoPart(t)
	edit.SetEdit(first)
	send(t, ghost, roomID, &event.Content{Parsed: edit}, partExtra("xma_attachment_0"))

	messages = f.messages(t, roomID)
	require.Len(t, messages, 1)
	require.Nil(t, messages[0].Media)
}

func TestShareStaysLabelInHistory(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	share := f.batch(roomID, 1)
	share.Events[0].Content = event.Content{Parsed: f.photoPart(t)}
	attachment := f.batch(roomID, 2)
	attachment.Events[0].Content = event.Content{Parsed: f.photoPart(t)}
	page := &mautrix.ReqBeeperBatchSend{Events: append(share.Events, attachment.Events...)}
	extras := []*bridgev2.MatrixSendExtra{partExtra("xma_attachment_0"), partExtra("blob_attachment_0")}

	// The second time is a redelivery.
	for range 2 {
		_, err := f.c.BatchSend(context.Background(), roomID, page, extras)
		require.NoError(t, err)

		messages := f.messages(t, roomID)
		require.Len(t, messages, 2)
		require.Nil(t, messages[0].Media)
		require.NotNil(t, messages[1].Media)
	}
}

func TestAttachmentPartKeepsReference(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)

	send(t, f.c.GhostIntent("42"), roomID, &event.Content{Parsed: f.photoPart(t)}, partExtra("blob_attachment_0"))

	require.NotNil(t, f.messages(t, roomID)[0].Media)
}

// Only an encrypted chat's media ID is built without its part.
func TestMessengerMediaIDIsNotRebuilt(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	mediaID := metaid.MakeMediaID(metaid.DirectMediaTypeMetaV2, "1", "mid.1", "")
	content := &event.MessageEventContent{MsgType: event.MsgImage, Body: "a.jpg", URL: f.uri(t, mediaID)}

	send(t, f.c.GhostIntent("42"), roomID, &event.Content{Parsed: content}, partExtra("1"))

	media := f.messages(t, roomID)[0].Media
	require.NotNil(t, media)
	require.Equal(t, []byte(mediaID), media.Ref)
}

// edit changes a message's content, as bridgev2 does for the part it names.
func (f *fixture) edit(t *testing.T, target id.EventID, partID networkid.PartID, content *event.MessageEventContent) {
	t.Helper()
	content.SetEdit(target)
	send(t, f.c.GhostIntent("42"), f.c.GenerateDeterministicRoomID(portalKey), &event.Content{Parsed: content}, partExtra(partID))
}

func TestEditDoesNotReplaceReference(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	first := send(t, f.c.GhostIntent("42"), roomID, &event.Content{Parsed: f.photoPart(t)}, partExtra(""))

	f.edit(t, first, "", &event.MessageEventContent{MsgType: event.MsgVideo, Body: "b.mp4", URL: f.uri(t, []byte("other"))})

	media := f.messages(t, roomID)[0].Media
	require.NotNil(t, media)
	require.Equal(t, "photo", media.Kind)
	require.Equal(t, []byte(testMediaID), media.Ref)
}

func TestEditNamesItsOwnPart(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	first := send(t, f.c.GhostIntent("42"), roomID, textContent("notice"), partExtra("1"))
	mediaID := metaid.MakeMediaID(metaid.DirectMediaTypeWhatsAppV2, "1", "mid.1", "")

	f.edit(t, first, "1", &event.MessageEventContent{MsgType: event.MsgImage, Body: "a.jpg", URL: f.uri(t, mediaID)})

	media := f.messages(t, roomID)[0].Media
	require.NotNil(t, media)
	require.Equal(t, []byte(metaid.MakeMediaID(metaid.DirectMediaTypeWhatsAppV2, "1", "mid.1", "1")), media.Ref)
}

// A send that ended "unknown" and then arrived shows once.
func TestArrivedUnknownSendShowsOnce(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	own, _, err := f.c.NewUserIntent(context.Background(), me, "token")
	require.NoError(t, err)
	_, err = f.st.UpsertMessage(context.Background(), store.Message{
		ID: "local", ChatID: string(roomID), SenderID: string(me), Body: "hello", FromMe: true,
		Status: "unknown", TimestampMS: time.Now().UnixMilli(),
	})
	require.NoError(t, err)

	echo := send(t, own, roomID, textContent("hello"), nil)

	messages := f.messages(t, roomID)
	require.Len(t, messages, 1)
	require.Equal(t, string(echo), messages[0].ID)
	require.Contains(t, f.events, Event{Type: "message", ChatID: string(roomID), MessageID: "local"})
}

// policy is a RequestPolicy that answers what it is told and records what it
// was asked.
type policy struct {
	request bool
	err     error
	asked   []asked
}

type asked struct {
	roomID id.RoomID
	key    networkid.PortalKey
	chat   store.Chat
	own    bool
}

func (p *policy) IsRequest(_ context.Context, roomID id.RoomID, key networkid.PortalKey, chat store.Chat, own bool) (bool, error) {
	p.asked = append(p.asked, asked{roomID, key, chat, own})
	return p.request, p.err
}

// bridgeInfo is what the bridge says about portalKey's chat.
func bridgeInfo(request bool) *event.Event {
	return &event.Event{
		Type: event.StateBridge,
		Content: event.Content{Parsed: &event.BridgeEventContent{
			Protocol: event.BridgeInfoSection{ID: "whatsapp"},
			Channel:  event.BridgeInfoSection{ID: string(portalKey.ID), Receiver: string(portalKey.Receiver), MessageRequest: request},
		}},
	}
}

// bridged tells the room's bridge info again.
func (f *fixture) bridged(t *testing.T, roomID id.RoomID, request bool) {
	t.Helper()
	_, err := f.c.BotIntent().SendState(context.Background(), roomID, event.StateBridge, "", &bridgeInfo(request).Content, time.Time{})
	require.NoError(t, err)
}

// withPolicy makes a room as the bridge does, with its bridge info in the
// initial state, so that the chat is first stored under the policy. The bridge
// says it is no request.
func (f *fixture) withPolicy(t *testing.T, p *policy) id.RoomID {
	t.Helper()
	f.c.RequestPolicy = p
	roomID, err := f.c.BotIntent().CreateRoom(context.Background(), &mautrix.ReqCreateRoom{
		IsDirect:          true,
		BeeperLocalRoomID: f.c.GenerateDeterministicRoomID(portalKey),
		InitialState:      []*event.Event{bridgeInfo(false)},
	})
	require.NoError(t, err)
	return roomID
}

func TestPolicyDecidesWhenAChatIsFirstStored(t *testing.T) {
	f := setup(t)
	p := &policy{request: true}
	roomID := f.withPolicy(t, p)
	// The bridge says it is no request: the policy has the say.
	require.True(t, f.chat(t, roomID).Request)
	require.NotEmpty(t, p.asked)
	require.Equal(t, roomID, p.asked[0].roomID)
	require.Equal(t, portalKey, p.asked[0].key)
	require.False(t, p.asked[0].own)
}

func TestPolicyIsNotAskedAgainAboutAStoredChat(t *testing.T) {
	f := setup(t)
	p := &policy{request: true}
	roomID := f.withPolicy(t, p)
	asks := len(p.asked)
	require.NoError(t, f.st.SetRequest(context.Background(), string(roomID), false))
	p.request = true
	f.bridged(t, roomID, true)
	require.False(t, f.chat(t, roomID).Request, "an accepted chat stays accepted")
	require.Len(t, p.asked, asks)
}

func TestPolicyAnswerNoMakesNoRequest(t *testing.T) {
	f := setup(t)
	roomID := f.withPolicy(t, &policy{})
	require.False(t, f.chat(t, roomID).Request)
}

func TestPolicyErrorKeepsARequest(t *testing.T) {
	f := setup(t)
	roomID := f.withPolicy(t, &policy{err: errors.New("no store")})
	require.True(t, f.chat(t, roomID).Request)
}

func TestWithoutInfoThePolicyGetsNoKey(t *testing.T) {
	f := setup(t)
	p := &policy{request: true}
	f.c.RequestPolicy = p
	roomID := f.room(t)
	require.True(t, f.chat(t, roomID).Request)
	require.Equal(t, networkid.PortalKey{}, p.asked[0].key)
}

func TestIncomingMessageAsksAgainWhileARequest(t *testing.T) {
	f := setup(t)
	p := &policy{request: true}
	roomID := f.withPolicy(t, p)
	p.asked = nil

	send(t, f.c.GhostIntent("42"), roomID, textContent("hi"), nil)
	require.True(t, f.chat(t, roomID).Request)
	require.Len(t, p.asked, 1)

	p.request = false
	send(t, f.c.GhostIntent("42"), roomID, textContent("hello"), nil)
	require.False(t, f.chat(t, roomID).Request)
	require.Len(t, p.asked, 2)

	// Cleared once: an accepted or ordinary chat is not asked about.
	p.request = true
	send(t, f.c.GhostIntent("42"), roomID, textContent("again"), nil)
	require.False(t, f.chat(t, roomID).Request)
	require.Len(t, p.asked, 2)
}

func TestOwnMessageInHistoryClearsARequest(t *testing.T) {
	f := setup(t)
	roomID := f.withPolicy(t, &policy{request: true})
	batch := f.batch(roomID, 1)
	batch.Events[0].Sender = me
	f.batchSend(t, roomID, batch)
	require.False(t, f.chat(t, roomID).Request)
}

func TestPolicyIsToldWhenTheOwnerHasWritten(t *testing.T) {
	f := setup(t)
	p := &policy{request: true}
	roomID := f.withPolicy(t, p)
	_, err := f.st.UpsertMessage(context.Background(), store.Message{ID: "own", ChatID: string(roomID), FromMe: true, TimestampMS: 1})
	require.NoError(t, err)
	p.asked = nil
	send(t, f.c.GhostIntent("42"), roomID, textContent("hi"), nil)
	require.Len(t, p.asked, 1)
	require.True(t, p.asked[0].own)
}

func TestOwnMessageClearsARequestAndSaysSo(t *testing.T) {
	f := setup(t)
	roomID := f.withPolicy(t, &policy{request: true})
	f.events = nil
	send(t, f.ownIntent(t), roomID, textContent("mine"), nil)
	require.False(t, f.chat(t, roomID).Request)
	require.Equal(t, []Event{
		{Type: "chat", ChatID: string(roomID)},
		{Type: "message", ChatID: string(roomID), MessageID: f.events[1].MessageID},
	}, f.events)
}

// The app asks the chat when it hears of a message: the flag must be there.
func TestRequestFlagIsSetBeforeTheMessageIsSunk(t *testing.T) {
	f := setup(t)
	roomID := f.withPolicy(t, &policy{request: true})
	var seen []bool
	f.c.sink = func(e Event) {
		if e.Type == "message" {
			chat, _, err := f.st.Chat(context.Background(), string(roomID))
			require.NoError(t, err)
			seen = append(seen, chat.Request)
		}
	}
	send(t, f.c.GhostIntent("42"), roomID, textContent("hi"), nil)
	require.Equal(t, []bool{true}, seen)
}

func TestWithoutAPolicyTheBridgeInfoDecides(t *testing.T) {
	f := setup(t)
	roomID := f.room(t)
	f.bridged(t, roomID, true)
	send(t, f.ownIntent(t), roomID, textContent("mine"), nil)
	require.True(t, f.chat(t, roomID).Request, "Messenger's requests are the bridge's to clear")
}

func TestAPersonsPictureIsKeptByTheURIThePersonWasGiven(t *testing.T) {
	ctx := context.Background()
	f := setup(t)
	anna, bob := f.c.GhostIntent("anna"), f.c.GhostIntent("bob")

	_, found, err := f.c.Avatar(ctx, "anna")
	require.NoError(t, err)
	require.False(t, found)

	one, _, err := anna.UploadMedia(ctx, "", []byte("one"), "", "image/png")
	require.NoError(t, err)
	require.NotEqual(t, placeholderURI, one)
	require.NoError(t, anna.SetAvatarURL(ctx, one))
	data, found, err := f.c.Avatar(ctx, "anna")
	require.NoError(t, err)
	require.True(t, found)
	require.Equal(t, []byte("one"), data)

	// A second person with the same picture shares it; a new one for the first drops the old one
	// only when no one else has it.
	same, _, err := bob.UploadMedia(ctx, "", []byte("one"), "", "image/png")
	require.NoError(t, err)
	require.Equal(t, one, same)
	require.NoError(t, bob.SetAvatarURL(ctx, same))
	two, _, err := anna.UploadMedia(ctx, "", []byte("two"), "", "image/png")
	require.NoError(t, err)
	require.NoError(t, anna.SetAvatarURL(ctx, two))
	data, _, err = f.c.Avatar(ctx, "anna")
	require.NoError(t, err)
	require.Equal(t, []byte("two"), data)
	data, found, err = f.c.Avatar(ctx, "bob")
	require.NoError(t, err)
	require.True(t, found)
	require.Equal(t, []byte("one"), data)
	require.NoError(t, bob.SetAvatarURL(ctx, ""))
	var left int
	require.NoError(t, f.c.db.QueryRow(ctx, "SELECT COUNT(*) FROM um_mx_avatar").Scan(&left))
	require.Equal(t, 1, left, "the picture no one has any more is gone")
}

func TestAnAttachmentUploadIsStillOnlyAReferenceAndASetNameKeepsThePicture(t *testing.T) {
	ctx := context.Background()
	f := setup(t)
	uri, _, err := f.c.GhostIntent("anna").UploadMedia(ctx, "!room", []byte("file"), "a.png", "image/png")
	require.NoError(t, err)
	require.Equal(t, placeholderURI, uri)

	anna := f.c.GhostIntent("anna")
	pic, _, err := anna.UploadMedia(ctx, "", []byte("pic"), "", "image/png")
	require.NoError(t, err)
	require.NoError(t, anna.SetAvatarURL(ctx, pic))
	require.NoError(t, anna.SetDisplayName(ctx, "Anna"))
	_, found, err := f.c.Avatar(ctx, "anna")
	require.NoError(t, err)
	require.True(t, found, "a name set later leaves the picture")
}
