package whatsapp_test

import (
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-whatsapp/pkg/connector"
	"go.mau.fi/mautrix-whatsapp/pkg/waid"
	"go.mau.fi/whatsmeow/proto/waE2E"
	"go.mau.fi/whatsmeow/types"
	"google.golang.org/protobuf/proto"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"

	"pigeon/engine/core"
	"pigeon/engine/fakewa"
	"pigeon/engine/localmatrix"
	"pigeon/engine/whatsapp"
)

func (a *account) hasBody(t *testing.T, chatID, body string) bool {
	t.Helper()
	list, err := a.e.Messages(ctx, chatID, 0, "")
	require.NoError(t, err)
	for _, m := range list {
		if m.Body == body {
			return true
		}
	}
	return false
}

func (a *account) preview(t *testing.T) string {
	t.Helper()
	chats, err := a.e.Chats(ctx)
	require.NoError(t, err)
	require.Len(t, chats, 1)
	return chats[0].Preview
}

func TestDisappearingMessageIsDeleted(t *testing.T) {
	a := friend(t)
	a.net.Deliver("bob", "m0", "bob", "stays")
	chatID := a.onlyChatID(t)
	a.waitMessages(t, chatID, 1)
	a.events.reset()
	a.net.DeliverDisappearing("bob", "m1", "bob", "gone soon", 600*time.Millisecond)
	a.waitMessages(t, chatID, 2)
	assert.Equal(t, "gone soon", a.preview(t))

	require.Eventually(t, func() bool { return !a.hasBody(t, chatID, "gone soon") }, 5*time.Second, 20*time.Millisecond)
	assert.Equal(t, "stays", a.preview(t), "the chat list no longer shows it")
	assert.True(t, a.events.saw(func(e localmatrix.Event) bool { return e.Type == "message" && e.ChatID == chatID }))
	assert.True(t, a.hasBody(t, chatID, "stays"))
}

func TestDisappearingFileIsRemovedWithIt(t *testing.T) {
	a := friend(t)
	a.net.Serve("ref", []byte("data"))
	a.net.DeliverMedia("bob", "m1", "bob", fakewa.Media{
		Kind: "photo", Name: "a.jpg", MIME: "image/jpeg", Size: 4, Ref: []byte("ref"), After: 1500 * time.Millisecond,
	})
	chatID := a.onlyChatID(t)
	msg := a.waitMessages(t, chatID, 1)[0]
	path, err := a.e.FetchMedia(ctx, msg.ID, nil)
	require.NoError(t, err)
	require.FileExists(t, path)

	require.Eventually(t, func() bool {
		list, err := a.e.Messages(ctx, chatID, 0, "")
		return err == nil && len(list) == 0
	}, 5*time.Second, 20*time.Millisecond)
	assert.NoFileExists(t, path)
}

func TestDisappearsAfterRestart(t *testing.T) {
	dir, net := t.TempDir(), fakewa.New()
	a := openAccount(t, "whatsapp1", dir, net)
	require.NoError(t, net.AddLogin(ctx))
	net.AddContact("bob", "Bob")
	net.Deliver("bob", "m0", "bob", "stays")
	chatID := a.onlyChatID(t)
	net.DeliverDisappearing("bob", "m1", "bob", "gone soon", 2*time.Second)
	a.waitMessages(t, chatID, 2)
	a.e.Close()

	time.Sleep(2500 * time.Millisecond)
	again := openAccount(t, "whatsapp1", dir, net)
	require.Eventually(t, func() bool {
		list, err := again.e.Messages(ctx, chatID, 0, "")
		return err == nil && len(list) == 1 && list[0].Body == "stays"
	}, 5*time.Second, 20*time.Millisecond)
}

func TestExpiredBeforeArrivalIsNotKept(t *testing.T) {
	a := friend(t)
	a.net.Deliver("bob", "m0", "bob", "stays")
	chatID := a.onlyChatID(t)
	a.waitMessages(t, chatID, 1)

	// Its time ran out while the phone was away.
	a.net.DeliverDisappearing("bob", "m1", "bob", "too late", -time.Minute)
	// A message after it shows the first has been dealt with.
	a.net.Deliver("bob", "m2", "bob", "after")
	require.Eventually(t, func() bool { return a.hasBody(t, chatID, "after") }, 5*time.Second, 10*time.Millisecond)
	require.Eventually(t, func() bool { return !a.hasBody(t, chatID, "too late") }, 5*time.Second, 20*time.Millisecond)
}

func TestNormalMessagesAreNotTouched(t *testing.T) {
	a := friend(t)
	a.net.Deliver("bob", "m0", "bob", "one")
	chatID := a.onlyChatID(t)
	a.net.Deliver("bob", "m1", "bob", "two")
	a.net.DeliverDisappearing("bob", "m2", "bob", "three", 300*time.Millisecond)
	a.waitMessages(t, chatID, 3)
	require.Eventually(t, func() bool { return !a.hasBody(t, chatID, "three") }, 5*time.Second, 20*time.Millisecond)
	time.Sleep(500 * time.Millisecond)
	assert.True(t, a.hasBody(t, chatID, "one"))
	assert.True(t, a.hasBody(t, chatID, "two"))
}

// A message that can be opened once is shown as a notice and keeps no file: it
// is for the official app.
func TestViewOnceShowsOpenInWhatsApp(t *testing.T) {
	network, _, err := whatsapp.New()
	require.NoError(t, err)
	e, err := core.Open(ctx, core.Config{DataDir: t.TempDir(), Key: make([]byte, 32), Network: network})
	require.NoError(t, err)
	defer e.Close()
	wa := network.(*connector.WhatsAppConnector)

	chat := types.NewJID("48123", types.DefaultUserServer)
	portal := &bridgev2.Portal{
		Bridge: wa.Bridge,
		Portal: &database.Portal{MXID: id.RoomID("!c:um"), PortalKey: networkid.PortalKey{ID: waid.MakePortalID(chat), Receiver: "15550100001"}},
	}
	msg := &waE2E.Message{ImageMessage: &waE2E.ImageMessage{
		Mimetype: proto.String("image/jpeg"), DirectPath: proto.String("/v/t62/abc"), ViewOnce: proto.Bool(true),
		MediaKey: []byte{1}, FileSHA256: []byte{2}, FileEncSHA256: []byte{3},
	}}
	info := &types.MessageInfo{MessageSource: types.MessageSource{Chat: chat, Sender: chat}, ID: "3EB0CCCC", Timestamp: time.Now()}

	converted := wa.MsgConv.ToMatrix(ctx, portal, nil, nil, msg, msg, info, false, false, nil)
	require.Len(t, converted.Parts, 1)
	content := converted.Parts[0].Content
	assert.Equal(t, event.MsgNotice, content.MsgType)
	assert.Contains(t, content.Body, "only open it on the WhatsApp app")
	assert.Empty(t, content.URL, "no file to fetch")
	if meta, ok := converted.Parts[0].DBMetadata.(*waid.MessageMetadata); ok && meta != nil {
		assert.Empty(t, meta.DirectMediaMeta, "no keys to fetch it kept")
	}
}

// What the bridge knows of the timer reaches the store, which the backup asks.
func TestTheStoreKnowsWhatDisappears(t *testing.T) {
	a := friend(t)
	a.net.Deliver("bob", "m0", "bob", "stays")
	chatID := a.onlyChatID(t)
	a.net.DeliverDisappearing("bob", "m1", "bob", "goes", time.Hour)
	a.waitMessages(t, chatID, 2)
	st := a.e.BackupStore()
	require.Eventually(t, func() bool {
		require.NoError(t, st.TakeTimers(ctx))
		gone, err := st.Expired(ctx, time.Now().Add(2*time.Hour).UnixMilli())
		require.NoError(t, err)
		return len(gone) == 1 && a.hasBody(t, chatID, "goes")
	}, 5*time.Second, 20*time.Millisecond)
	now, err := st.Expired(ctx, time.Now().Add(30*time.Minute).UnixMilli())
	require.NoError(t, err)
	require.Empty(t, now)
}
