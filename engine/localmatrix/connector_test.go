package localmatrix

import (
	"context"
	"io"
	"path/filepath"
	"strconv"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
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
	messages, err := f.st.Messages(context.Background(), string(roomID), 1<<62, 100)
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
