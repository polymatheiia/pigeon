package whatsapp_test

import (
	"os"
	"path/filepath"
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

	"unifiedmessenger/engine/core"
	"unifiedmessenger/engine/fakewa"
	"unifiedmessenger/engine/store"
	"unifiedmessenger/engine/whatsapp"
)

// friend is a linked account with a contact, so that its chats are not requests.
func friend(t *testing.T) *account {
	t.Helper()
	a := newAccount(t, "whatsapp1")
	a.net.AddContact("bob", "Bob")
	return a
}

// waitMessages returns the chat's messages once there are n.
func (a *account) waitMessages(t *testing.T, chatID string, n int) []store.Message {
	t.Helper()
	var list []store.Message
	require.Eventually(t, func() bool {
		var err error
		list, err = a.e.Messages(ctx, chatID, 0, "")
		return err == nil && len(list) == n
	}, 5*time.Second, 10*time.Millisecond)
	return list
}

func (a *account) onlyChatID(t *testing.T) string {
	t.Helper()
	var id string
	require.Eventually(t, func() bool {
		chats, err := a.e.Chats(ctx)
		if err != nil || len(chats) != 1 {
			return false
		}
		id = chats[0].ID
		return true
	}, 5*time.Second, 10*time.Millisecond)
	return id
}

func TestPhotoVideoVoiceFileKeepReferences(t *testing.T) {
	a := friend(t)
	media := []fakewa.Media{
		{Kind: "photo", Name: "a.jpg", MIME: "image/jpeg", Size: 11, Ref: []byte("ref-photo")},
		{Kind: "video", Name: "b.mp4", MIME: "video/mp4", Size: 22, Ref: []byte("ref-video")},
		{Kind: "voice", Name: "c.ogg", MIME: "audio/ogg; codecs=opus", Size: 33, Ref: []byte("ref-voice")},
		{Kind: "file", Name: "d.pdf", MIME: "application/pdf", Size: 44, Ref: []byte("ref-file")},
	}
	for i, m := range media {
		a.net.DeliverMedia("bob", "m"+string(rune('1'+i)), "bob", m)
	}
	list := a.waitMessages(t, a.onlyChatID(t), len(media))

	byRef := map[string]*store.Media{}
	for _, m := range list {
		require.NotNil(t, m.Media)
		byRef[string(m.Media.Ref)] = m.Media
	}
	for _, want := range media {
		got := byRef[string(want.Ref)]
		require.NotNil(t, got, want.Kind)
		assert.Equal(t, want.Kind, got.Kind)
		assert.Equal(t, want.Name, got.Name)
		assert.Equal(t, want.MIME, got.MIME)
		assert.Equal(t, want.Size, got.Size)
		assert.Empty(t, got.Path, "nothing is downloaded before it is asked for")
	}
	assert.Empty(t, a.net.Downloads())
}

func TestVoiceNoteIsVoice(t *testing.T) {
	a := friend(t)
	a.net.DeliverMedia("bob", "m1", "bob", fakewa.Media{Kind: "voice", Name: "v.ogg", MIME: "audio/ogg; codecs=opus", Size: 5, Ref: []byte("v")})
	a.net.DeliverMedia("bob", "m2", "bob", fakewa.Media{Kind: "audio", Name: "song.ogg", MIME: "audio/ogg; codecs=opus", Size: 5, Ref: []byte("s")})
	kinds := map[string]string{}
	for _, m := range a.waitMessages(t, a.onlyChatID(t), 2) {
		kinds[string(m.Media.Ref)] = m.Media.Kind
	}
	assert.Equal(t, map[string]string{"v": "voice", "s": "audio"}, kinds)
}

func TestStickerIsAPhoto(t *testing.T) {
	a := friend(t)
	a.net.DeliverMedia("bob", "m1", "bob", fakewa.Media{Kind: "sticker", Name: "sticker.webp", MIME: "image/webp", Size: 5, Ref: []byte("st")})
	list := a.waitMessages(t, a.onlyChatID(t), 1)
	require.NotNil(t, list[0].Media)
	assert.Equal(t, "photo", list[0].Media.Kind)
}

func TestFetchWritesFileWithWhatsAppIDs(t *testing.T) {
	a := friend(t)
	ref := string(waid.MakeMediaID(&types.MessageInfo{
		MessageSource: types.MessageSource{Chat: types.NewJID("48123", types.DefaultUserServer), Sender: types.NewJID("48123", types.DefaultUserServer)},
		ID:            "3EB0AAAA",
	}, "", "login", []byte{1, 2, 3}))
	a.net.Serve(ref, []byte("photo bytes"))
	a.net.DeliverMedia("bob", "m1", "bob", fakewa.Media{Kind: "photo", Name: "a.jpg", MIME: "image/jpeg", Size: 11, Ref: []byte(ref)})
	msg := a.waitMessages(t, a.onlyChatID(t), 1)[0]

	path, err := a.e.FetchMedia(ctx, msg.ID, nil)
	require.NoError(t, err)
	data, err := os.ReadFile(path)
	require.NoError(t, err)
	assert.Equal(t, "photo bytes", string(data))
	assert.Equal(t, []string{ref}, a.net.Downloads())

	again, err := a.e.FetchMedia(ctx, msg.ID, nil)
	require.NoError(t, err)
	assert.Equal(t, path, again)
	assert.Len(t, a.net.Downloads(), 1, "the file is kept: no second request")
}

func TestFileWhatsAppNoLongerKeepsIsGone(t *testing.T) {
	a := friend(t)
	a.net.DeliverMedia("bob", "m1", "bob", fakewa.Media{Kind: "photo", Name: "a.jpg", MIME: "image/jpeg", Size: 11, Ref: []byte("old")})
	msg := a.waitMessages(t, a.onlyChatID(t), 1)[0]

	_, err := a.e.FetchMedia(ctx, msg.ID, nil)
	assert.ErrorIs(t, err, core.ErrMediaGone)
}

// write makes a file of the given content to send.
func write(t *testing.T, name, content string) string {
	t.Helper()
	path := filepath.Join(t.TempDir(), name)
	require.NoError(t, os.WriteFile(path, []byte(content), 0o600))
	return path
}

func TestSendEachKind(t *testing.T) {
	for _, chat := range []struct {
		name   string
		direct bool
	}{{"bob", true}, {"g1", false}} {
		t.Run(chat.name, func(t *testing.T) {
			a := friend(t)
			a.net.AddChat(chat.name, fakewa.ChatSpec{Direct: chat.direct})
			a.net.Deliver(chat.name, "m0", "bob", "hi")
			chatID := a.onlyChatID(t)
			a.waitMessages(t, chatID, 1)

			sends := []struct {
				kind, mime, name string
				want             event.MessageType
				voice            bool
			}{
				{"photo", "image/jpeg", "p.jpg", event.MsgImage, false},
				{"video", "video/mp4", "v.mp4", event.MsgVideo, false},
				{"voice", "audio/ogg; codecs=opus", "r.ogg", event.MsgAudio, true},
				{"audio", "audio/mpeg", "s.mp3", event.MsgAudio, false},
				{"file", "application/zip", "z.zip", event.MsgFile, false},
			}
			for _, s := range sends {
				_, err := a.e.SendFile(ctx, chatID, write(t, s.name, "data"), s.kind, s.mime, s.name, store.MediaInfo{})
				require.NoError(t, err, s.kind)
			}
			files := a.net.Files()
			require.Len(t, files, len(sends))
			for i, s := range sends {
				assert.Equal(t, s.want, files[i].MsgType, s.kind)
				assert.Equal(t, s.voice, files[i].Voice, s.kind)
				assert.Equal(t, s.name, files[i].Name, s.kind)
				assert.Equal(t, s.mime, files[i].MIME, s.kind)
			}
		})
	}
}

func TestVoiceOfTheWrongTypeGoesAsAFile(t *testing.T) {
	a := friend(t)
	a.net.Deliver("bob", "m0", "bob", "hi")
	chatID := a.onlyChatID(t)
	_, err := a.e.SendFile(ctx, chatID, write(t, "v.m4a", "data"), "voice", "audio/mp4", "v.m4a", store.MediaInfo{})
	require.NoError(t, err)
	files := a.net.Files()
	require.Len(t, files, 1)
	assert.Equal(t, event.MsgFile, files[0].MsgType)
	assert.False(t, files[0].Voice)
}

func TestHugeFileIsRefusedBeforeCopy(t *testing.T) {
	a := friend(t)
	a.net.Deliver("bob", "m0", "bob", "hi")
	chatID := a.onlyChatID(t)
	a.waitMessages(t, chatID, 1)
	dir := filepath.Join(a.dir, "media")
	before, _ := os.ReadDir(dir)

	// The chat takes 2000 MB; the engine copies and holds 100 MB at most.
	huge := write(t, "huge.bin", "")
	require.NoError(t, os.Truncate(huge, 100_000_001))
	_, err := a.e.SendFile(ctx, chatID, huge, "file", "application/octet-stream", "huge.bin", store.MediaInfo{})
	require.ErrorIs(t, err, core.ErrTooLarge)

	assert.Zero(t, a.net.Attempts())
	a.waitMessages(t, chatID, 1)
	after, _ := os.ReadDir(dir)
	assert.Len(t, after, len(before), "nothing was copied")
}

func TestEmptyAndMissingFile(t *testing.T) {
	a := friend(t)
	a.net.Deliver("bob", "m0", "bob", "hi")
	chatID := a.onlyChatID(t)
	a.waitMessages(t, chatID, 1)

	_, err := a.e.SendFile(ctx, chatID, write(t, "empty", ""), "file", "text/plain", "empty", store.MediaInfo{})
	assert.Error(t, err)
	_, err = a.e.SendFile(ctx, chatID, filepath.Join(t.TempDir(), "gone"), "file", "text/plain", "gone", store.MediaInfo{})
	assert.Error(t, err)
	assert.Zero(t, a.net.Attempts())
	a.waitMessages(t, chatID, 1)
}

func TestUnnamedFileGetsAName(t *testing.T) {
	a := friend(t)
	a.net.Deliver("bob", "m0", "bob", "hi")
	chatID := a.onlyChatID(t)

	for _, name := range []string{"", "../../x"} {
		_, err := a.e.SendFile(ctx, chatID, write(t, "src", "data"), "file", "application/pdf", name, store.MediaInfo{})
		require.NoError(t, err)
	}
	files := a.net.Files()
	require.Len(t, files, 2)
	assert.Equal(t, "file.pdf", files[0].Name)
	// Whatever name it is sent under, the copy sits in the media directory.
	err := filepath.WalkDir(a.dir, func(path string, d os.DirEntry, err error) error {
		require.NoError(t, err)
		rel, relErr := filepath.Rel(a.dir, path)
		require.NoError(t, relErr)
		assert.NotContains(t, rel, "..")
		return nil
	})
	require.NoError(t, err)
	entries, err := os.ReadDir(filepath.Join(a.dir, "media"))
	require.NoError(t, err)
	assert.Len(t, entries, 2)
	_, statErr := os.Stat(filepath.Join(filepath.Dir(a.dir), "x"))
	assert.True(t, os.IsNotExist(statErr))
}

// The real converter, given a photo that WhatsApp announced, makes a reference
// and fetches nothing: its client is nil, and any request would panic.
func TestIncomingMediaMakesNoRequest(t *testing.T) {
	network, _, err := whatsapp.New()
	require.NoError(t, err)
	e, err := core.Open(ctx, core.Config{DataDir: t.TempDir(), Key: make([]byte, 32), Network: network})
	require.NoError(t, err)
	defer e.Close()
	wa := network.(*connector.WhatsAppConnector)
	require.True(t, wa.MsgConv.DirectMedia, "the engine turns direct media on")

	chat := types.NewJID("48123", types.DefaultUserServer)
	portal := &bridgev2.Portal{
		Bridge: wa.Bridge,
		Portal: &database.Portal{
			MXID:      id.RoomID("!c:um"),
			PortalKey: networkid.PortalKey{ID: waid.MakePortalID(chat), Receiver: "15550100001"},
		},
	}
	msg := &waE2E.Message{ImageMessage: &waE2E.ImageMessage{
		Mimetype: proto.String("image/jpeg"), FileLength: proto.Uint64(1234),
		DirectPath: proto.String("/v/t62/abc"), MediaKey: []byte{1}, FileSHA256: []byte{2}, FileEncSHA256: []byte{3},
	}}
	info := &types.MessageInfo{MessageSource: types.MessageSource{Chat: chat, Sender: chat}, ID: "3EB0BBBB", Timestamp: time.Now()}

	converted := wa.MsgConv.ToMatrix(ctx, portal, nil, nil, msg, msg, info, false, false, nil)
	require.Len(t, converted.Parts, 1)
	part := converted.Parts[0]
	assert.Equal(t, event.MsgImage, part.Content.MsgType)
	_, err = part.Content.URL.Parse()
	require.NoError(t, err, "the part holds a content URI, not a download")
	assert.NotEmpty(t, part.DBMetadata.(*waid.MessageMetadata).DirectMediaMeta, "the keys to fetch it later")
}
