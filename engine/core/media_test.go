package core

import (
	"encoding/json"
	"fmt"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/connector"
	"go.mau.fi/mautrix-meta/pkg/messagix/table"
	"go.mau.fi/mautrix-meta/pkg/metaid"
	"go.mau.fi/mautrix-meta/pkg/msgconv"
	"go.mau.fi/whatsmeow/proto/waArmadilloApplication"
	"go.mau.fi/whatsmeow/proto/waConsumerApplication"
	"go.mau.fi/whatsmeow/proto/waMediaTransport"
	"go.mau.fi/whatsmeow/types/events"
	"google.golang.org/protobuf/proto"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"
)

// convertAttachment converts a plain-chat message with one file, as the engine's
// network would, and returns how often the file was requested.
func convertAttachment(t *testing.T, e *Engine) int32 {
	t.Helper()
	var requests atomic.Int32
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		requests.Add(1)
		_, _ = w.Write([]byte("file"))
	}))
	defer server.Close()

	converter := e.cfg.Network.(*connector.MetaConnector).MsgConv
	portal := &bridgev2.Portal{
		Portal: &database.Portal{PortalKey: networkid.PortalKey{ID: "1", Receiver: "2"}, MXID: "!chat:local"},
		Bridge: e.br,
	}
	login := &bridgev2.UserLogin{UserLogin: &database.UserLogin{ID: "2"}}
	converted, err := converter.ToMatrix(ctx, portal, nil, login, e.br.Bot, "mid.1", &table.WrappedMessage{
		LSInsertMessage: &table.LSInsertMessage{},
		BlobAttachments: []*table.LSInsertBlobAttachment{{
			Filename:       "a.txt",
			PlayableUrl:    server.URL,
			AttachmentFbid: "3",
			AttachmentType: table.AttachmentTypeFile,
		}},
	})
	require.NoError(t, err)
	require.Len(t, converted.Parts, 1)
	mediaID, err := e.br.Matrix.ParseContentURI(ctx, converted.Parts[0].Content.URL)
	require.NoError(t, err)
	info, err := metaid.ParseMediaID(mediaID)
	require.NoError(t, err)
	assert.Equal(t, networkid.MessageID("mid.1"), info.MessageID)
	return requests.Load()
}

func TestAttachmentsAreNotRequested(t *testing.T) {
	e := openMeta(t)

	assert.Zero(t, convertAttachment(t, e))
}

// Resume builds a new converter.
func TestAttachmentsAreNotRequestedAfterResume(t *testing.T) {
	e := openMeta(t)
	e.halt("test")
	require.NoError(t, e.Resume(resumeConfirmation))

	assert.Zero(t, convertAttachment(t, e))
}

// An encrypted attachment has its own download path, through the encrypted
// client. There is none here, so asking it for the file would leave a notice.
func TestEncryptedAttachmentsAreNotRequested(t *testing.T) {
	e := openMeta(t)

	image := &waConsumerApplication.ConsumerApplication_ImageMessage{}
	require.NoError(t, image.Set(&waMediaTransport.ImageTransport{
		Ancillary: &waMediaTransport.ImageTransport_Ancillary{},
		Integral: &waMediaTransport.ImageTransport_Integral{Transport: &waMediaTransport.WAMediaTransport{
			Integral:  &waMediaTransport.WAMediaTransport_Integral{DirectPath: proto.String("/file")},
			Ancillary: &waMediaTransport.WAMediaTransport_Ancillary{Mimetype: proto.String("image/jpeg")},
		}},
	}))
	converter := e.cfg.Network.(*connector.MetaConnector).MsgConv
	portal := &bridgev2.Portal{
		Portal: &database.Portal{PortalKey: networkid.PortalKey{ID: "1", Receiver: "2"}, MXID: "!chat:local"},
		Bridge: e.br,
	}
	login := &bridgev2.UserLogin{UserLogin: &database.UserLogin{ID: "2"}}
	converted := converter.WhatsAppToMatrix(ctx, portal, nil, nil, login, e.br.Bot, "mid.2", &events.FBMessage{
		Message: &waConsumerApplication.ConsumerApplication{Payload: &waConsumerApplication.ConsumerApplication_Payload{
			Payload: &waConsumerApplication.ConsumerApplication_Payload_Content{
				Content: &waConsumerApplication.ConsumerApplication_Content{
					Content: &waConsumerApplication.ConsumerApplication_Content_ImageMessage{ImageMessage: image},
				},
			},
		}},
	})

	require.Len(t, converted.Parts, 1)
	assert.Equal(t, event.MsgImage, converted.Parts[0].Content.MsgType)
}

// The connector tells a share from an attachment by the library's part ID.
func TestConvertedShareStaysLabel(t *testing.T) {
	e := openMeta(t)
	converter := e.cfg.Network.(*connector.MetaConnector).MsgConv
	portal := &bridgev2.Portal{
		Portal: &database.Portal{PortalKey: networkid.PortalKey{ID: "1", Receiver: "2"}, MXID: "!chat:local"},
		Bridge: e.br,
	}
	login := &bridgev2.UserLogin{UserLogin: &database.UserLogin{ID: "2"}}

	// With text, the library merges it into the share's part.
	for i, text := range []string{"", "look"} {
		messageID := networkid.MessageID(fmt.Sprintf("mid.%d", i))
		converted, err := converter.ToMatrix(ctx, portal, nil, login, e.br.Bot, messageID, &table.WrappedMessage{
			LSInsertMessage: &table.LSInsertMessage{Text: text},
			XMAAttachments: []*table.WrappedXMA{{
				LSInsertXmaAttachment: &table.LSInsertXmaAttachment{
					PreviewUrl:         "http://127.0.0.1:1/p.jpg",
					PreviewUrlMimeType: "image/jpeg",
					AttachmentFbid:     "3",
					AttachmentType:     table.AttachmentTypeImage,
				},
				CTA: &table.LSInsertAttachmentCta{Type_: "xma_web_url", ActionUrl: "https://example.com/"},
			}},
		})
		require.NoError(t, err)
		require.Len(t, converted.Parts, 1)
		part := converted.Parts[0]
		_, err = e.br.Matrix.ParseContentURI(ctx, part.Content.URL)
		require.NoError(t, err, "the share has a file")
		_, err = e.br.Bot.SendMessage(ctx, portal.MXID, part.Type, &event.Content{Parsed: part.Content, Raw: part.Extra},
			&bridgev2.MatrixSendExtra{MessageMeta: &database.Message{ID: messageID, PartID: part.ID, Room: portal.PortalKey}})
		require.NoError(t, err)
	}

	messages, err := e.Messages(ctx, string(portal.MXID), 0, "")
	require.NoError(t, err)
	require.Len(t, messages, 2)
	for _, message := range messages {
		assert.Nil(t, message.Media)
	}
}

// The library builds an encrypted file's media ID before it numbers the parts,
// and downloads the first part for an ID that names none.
func TestEncryptedAlbumPhotosKeepTheirOwnReference(t *testing.T) {
	e := openMeta(t)
	transports := make([]*waMediaTransport.ImageTransport, 2)
	for i := range transports {
		transports[i] = &waMediaTransport.ImageTransport{
			Ancillary: &waMediaTransport.ImageTransport_Ancillary{},
			Integral: &waMediaTransport.ImageTransport_Integral{Transport: &waMediaTransport.WAMediaTransport{
				Integral:  &waMediaTransport.WAMediaTransport_Integral{DirectPath: proto.String(fmt.Sprintf("/file%d", i))},
				Ancillary: &waMediaTransport.WAMediaTransport_Ancillary{Mimetype: proto.String("image/jpeg")},
			}},
		}
	}
	gallery := &waArmadilloApplication.Armadillo_Content_ImageGalleryMessage{}
	require.NoError(t, gallery.Set(transports))
	converter := e.cfg.Network.(*connector.MetaConnector).MsgConv
	portal := &bridgev2.Portal{
		Portal: &database.Portal{PortalKey: networkid.PortalKey{ID: "1", Receiver: "2"}, MXID: "!chat:local"},
		Bridge: e.br,
	}
	login := &bridgev2.UserLogin{UserLogin: &database.UserLogin{ID: "2"}}

	converted := converter.WhatsAppToMatrix(ctx, portal, nil, nil, login, e.br.Bot, "mid.3", &events.FBMessage{
		Message: &waArmadilloApplication.Armadillo{Payload: &waArmadilloApplication.Armadillo_Payload{
			Payload: &waArmadilloApplication.Armadillo_Payload_Content{
				Content: &waArmadilloApplication.Armadillo_Content{
					Content: &waArmadilloApplication.Armadillo_Content_ImageGalleryMessage_{ImageGalleryMessage: gallery},
				},
			},
		}},
	})
	require.Len(t, converted.Parts, 2)
	for i, part := range converted.Parts {
		_, err := e.br.Bot.SendMessage(ctx, portal.MXID, part.Type, &event.Content{Parsed: part.Content, Raw: part.Extra},
			&bridgev2.MatrixSendExtra{
				Timestamp:   time.UnixMilli(int64(i + 1)),
				MessageMeta: &database.Message{ID: "mid.3", PartID: part.ID, Room: portal.PortalKey},
			})
		require.NoError(t, err)
	}

	messages, err := e.Messages(ctx, string(portal.MXID), 0, "")
	require.NoError(t, err)
	require.Len(t, messages, 2)
	for i, message := range messages {
		require.NotNil(t, message.Media)
		assert.Equal(t, "photo", message.Media.Kind)
		assert.Equal(t, "image/jpeg", message.Media.MIME)
		info, err := metaid.ParseMediaID(message.Media.Ref)
		require.NoError(t, err)
		assert.Equal(t, metaid.DirectMediaTypeWhatsAppV2, info.Type)
		assert.Equal(t, networkid.UserLoginID("2"), info.UserID)
		assert.Equal(t, networkid.MessageID("mid.3"), info.MessageID)
		assert.Equal(t, converted.Parts[i].ID, info.PartID)

		// The download reads where the file is from the part that the ID names.
		var stored msgconv.DirectMediaWhatsApp
		require.NoError(t, json.Unmarshal(converted.Parts[i].DBMetadata.(*metaid.MessageMetadata).DirectMediaMeta, &stored))
		assert.Equal(t, fmt.Sprintf("/file%d", i), stored.DirectPath)
	}
	assert.NotEqual(t, messages[0].Media.Ref, messages[1].Media.Ref)
}

// A late-decrypted message arrives as an edit of the notice stored for it.
func TestLateDecryptedMessageKeepsReference(t *testing.T) {
	mediaID := metaid.MakeMediaID(metaid.DirectMediaTypeWhatsAppV2, "2", "m1", "")
	for name, test := range map[string]struct {
		eventType event.Type
		content   func(id.ContentURIString) *event.MessageEventContent
		kind      string
	}{
		"image": {event.EventMessage, func(uri id.ContentURIString) *event.MessageEventContent {
			return &event.MessageEventContent{MsgType: event.MsgImage, Body: "image.jpg", URL: uri}
		}, "photo"},
		"encrypted voice": {event.EventMessage, func(uri id.ContentURIString) *event.MessageEventContent {
			return &event.MessageEventContent{MsgType: event.MsgAudio, Body: "audio.ogg",
				File: &event.EncryptedFileInfo{URL: uri}, MSC3245Voice: &event.MSC3245Voice{}}
		}, "voice"},
		"sticker": {event.EventSticker, func(uri id.ContentURIString) *event.MessageEventContent {
			return &event.MessageEventContent{Body: "sticker.webp", URL: uri}
		}, "photo"},
	} {
		t.Run(name, func(t *testing.T) {
			e, net, _ := loggedIn(t)
			net.Deliver("c1", "m1", "bob", "Decrypting message failed")
			uri, err := e.br.Matrix.GenerateContentURI(ctx, mediaID)
			require.NoError(t, err)
			content := test.content(uri)

			net.DeliverDecrypted("c1", "m1", "bob", &bridgev2.ConvertedMessagePart{Type: test.eventType, Content: content})

			got := messages(t, e, onlyChat(t, e).ID)
			require.Len(t, got, 1)
			assert.Equal(t, content.Body, got[0].Body)
			require.NotNil(t, got[0].Media)
			assert.Equal(t, test.kind, got[0].Media.Kind)
			assert.Equal(t, content.Body, got[0].Media.Name)
			assert.Equal(t, []byte(mediaID), got[0].Media.Ref)
		})
	}
}

// Receiving a photo in a plain chat keeps a reference and asks the CDN for nothing.
func TestReceivingAPhotoMakesNoRequest(t *testing.T) {
	var requests atomic.Int32
	cdn := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) {
		requests.Add(1)
		_, _ = w.Write([]byte("jpeg"))
	}))
	t.Cleanup(cdn.Close)
	e := openMeta(t)
	converter := e.cfg.Network.(*connector.MetaConnector).MsgConv
	portal := &bridgev2.Portal{
		Portal: &database.Portal{PortalKey: networkid.PortalKey{ID: "1", Receiver: "2"}, MXID: "!chat:local"},
		Bridge: e.br,
	}
	login := &bridgev2.UserLogin{UserLogin: &database.UserLogin{ID: "2"}}

	converted, err := converter.ToMatrix(ctx, portal, nil, login, e.br.Bot, "mid.9", &table.WrappedMessage{
		LSInsertMessage: &table.LSInsertMessage{},
		BlobAttachments: []*table.LSInsertBlobAttachment{{
			AttachmentFbid:     "7",
			AttachmentType:     table.AttachmentTypeImage,
			PreviewUrl:         cdn.URL + "/p.jpg",
			PreviewUrlMimeType: "image/jpeg",
			Filename:           "p.jpg",
		}},
	})

	require.NoError(t, err)
	require.Len(t, converted.Parts, 1)
	assert.Equal(t, event.MsgImage, converted.Parts[0].Content.MsgType)
	assert.Zero(t, requests.Load(), "the file is fetched when the screen asks, not on arrival")
}
