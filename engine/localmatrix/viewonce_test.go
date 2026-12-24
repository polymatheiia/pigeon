package localmatrix

import (
	"context"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"maunium.net/go/mautrix/event"
)

// A view-once message must not be kept: neither its file nor a way to fetch it.
func TestAViewOnceMessageIsOnlyALine(t *testing.T) {
	f := setup(t)
	f.c.HideViewOnce = true
	roomID := f.room(t)
	_, err := f.c.GhostIntent("42").SendMessage(context.Background(), roomID, event.EventMessage, &event.Content{
		Parsed: &event.MessageEventContent{
			MsgType: event.MsgImage, Body: "secret.jpg", URL: "mxc://x/y",
			BeeperViewLimited: &event.BeeperViewLimitedMedia{Type: "count", Count: 1},
		},
	}, nil)
	require.NoError(t, err)
	messages := f.messages(t, roomID)
	require.Len(t, messages, 1)
	assert.Equal(t, viewOnceLine, messages[0].Body)
	assert.Nil(t, messages[0].Media)
}
