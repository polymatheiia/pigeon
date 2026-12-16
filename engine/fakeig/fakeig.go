// Package fakeig is a scripted Instagram network for tests. Nothing leaves the
// process. It is the Messenger fake (fakenet) answering as Instagram does:
// the connector's own capabilities and limits, its cookie login with no
// encrypted-history step, and the part its converter makes for a shared post.
package fakeig

import (
	"bytes"
	"context"
	"io"
	"slices"
	"sync"

	"go.mau.fi/mautrix-meta/pkg/igconnector"
	"go.mau.fi/mautrix-meta/pkg/instameow"
	"go.mau.fi/mautrix-meta/pkg/messagix/table"
	"maunium.net/go/mautrix"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/format"
	"maunium.net/go/mautrix/id"
	"maunium.net/go/mautrix/mediaproxy"

	"unifiedmessenger/engine/fakenet"
)

// Network is the fake. Everything of fakenet.Network is available on it.
type Network struct {
	*fakenet.Network
	mu        sync.Mutex
	served    map[string][]byte
	downloads []string
}

// New makes an Instagram fake. Each engine takes a Network of its own.
func New() *Network {
	base := fakenet.New()
	base.SetVariant(fakenet.Variant{
		NetworkID:     "instagram",
		Display:       "Instagram",
		General:       (&igconnector.IGConnector{}).GetCapabilities,
		Capabilities:  capabilities,
		Init:          func(br *bridgev2.Bridge) { (&igconnector.IGConnector{}).Init(br) },
		Flow:          igconnector.FlowIDCookies,
		Cookies:       []string{"sessionid", "csrftoken", "ds_user_id"},
		CookieDomain:  "instagram.com",
		NoHistoryStep: true,
		NoUserAgent:   true,
		DirectType:    table.ONE_TO_ONE,
	})
	return &Network{Network: base, served: map[string][]byte{}}
}

// Media is a file someone sends.
type Media struct {
	Kind, Name, MIME string
	Size             int64
	Ref              []byte
}

// DeliverShare receives a shared post or reel the way the converter makes it
// when fetching shared posts is off: the title and the link as text, and the
// link also in the part's extra fields.
func (n *Network) DeliverShare(chatID, msgID, senderID, title, url string) {
	caption := "<strong>" + title + "</strong>"
	if url != "" {
		caption += `<p><a href="` + url + `">` + url + `</a></p>`
	}
	content := format.HTMLToContent(caption)
	part := &bridgev2.ConvertedMessagePart{Type: event.EventMessage, Content: &content}
	if url != "" {
		part.Extra = map[string]any{"external_url": url, "com.beeper.meta.full_post_title": title}
	}
	n.DeliverPart(chatID, msgID, senderID, part)
}

// DeliverMedia receives a file. The part's URL is the engine's media URI of Ref.
func (n *Network) DeliverMedia(chatID, msgID, senderID string, m Media) {
	n.DeliverConverted(chatID, msgID, senderID, func(ctx context.Context, portal *bridgev2.Portal) (*bridgev2.ConvertedMessagePart, error) {
		uri, err := portal.Bridge.Matrix.GenerateContentURI(ctx, networkid.MediaID(m.Ref))
		if err != nil {
			return nil, err
		}
		return &bridgev2.ConvertedMessagePart{Type: event.EventMessage, Content: fileContent(m, uri)}, nil
	})
}

func fileContent(m Media, uri id.ContentURIString) *event.MessageEventContent {
	content := &event.MessageEventContent{
		MsgType:  event.MsgFile,
		Body:     m.Name,
		FileName: m.Name,
		URL:      uri,
		Info:     &event.FileInfo{MimeType: m.MIME, Size: int(m.Size)},
	}
	switch m.Kind {
	case "photo":
		content.MsgType = event.MsgImage
	case "video":
		content.MsgType = event.MsgVideo
	case "voice":
		content.MsgType = event.MsgAudio
		content.MSC3245Voice = &event.MSC3245Voice{}
	case "audio":
		content.MsgType = event.MsgAudio
	}
	return content
}

// SetFile makes the network hand out data for a file reference.
func (n *Network) SetFile(ref string, data []byte) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.served[ref] = data
}

// Downloads returns the references the engine asked for, in order.
func (n *Network) Downloads() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.downloads)
}

// Download is the network's file service, as the real connector's.
func (n *Network) Download(_ context.Context, mediaID networkid.MediaID, _ map[string]string) (mediaproxy.GetMediaResponse, error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.downloads = append(n.downloads, string(mediaID))
	data, ok := n.served[string(mediaID)]
	if !ok {
		return nil, mautrix.RespError{ErrCode: "M_NOT_FOUND", StatusCode: 404}
	}
	return &mediaproxy.GetMediaResponseData{
		Reader:        io.NopCloser(bytes.NewReader(data)),
		ContentLength: int64(len(data)),
	}, nil
}

// capabilities is what a chat takes, from the real connector: asked about a
// portal that is not a one-to-one chat, which would touch unexported state.
// The limits are the same for both.
func capabilities(ctx context.Context, _ *bridgev2.Portal) *event.RoomFeatures {
	group := &bridgev2.Portal{Portal: &database.Portal{RoomType: database.RoomTypeGroupDM}}
	return (&igconnector.IGClient{Client: &instameow.Client{}}).GetCapabilities(ctx, group)
}
