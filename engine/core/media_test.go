package core

import (
	"fmt"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/connector"
	"go.mau.fi/mautrix-meta/pkg/messagix/table"
	"go.mau.fi/mautrix-meta/pkg/metaid"
	"go.mau.fi/whatsmeow/proto/waConsumerApplication"
	"go.mau.fi/whatsmeow/proto/waMediaTransport"
	"go.mau.fi/whatsmeow/types/events"
	"google.golang.org/protobuf/proto"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/event"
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

	messages, err := e.Messages(ctx, string(portal.MXID), 0)
	require.NoError(t, err)
	require.Len(t, messages, 2)
	for _, message := range messages {
		assert.Nil(t, message.Media)
	}
}
