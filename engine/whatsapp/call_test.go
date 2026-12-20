package whatsapp

import (
	"context"
	"errors"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/whatsmeow/types"
	"maunium.net/go/mautrix/bridgev2/networkid"
)

func TestARingingCallsLineNamesWhoToRejectAndWhichCall(t *testing.T) {
	var from types.JID
	var callID string
	reject := func(_ context.Context, callFrom types.JID, id string) error {
		from, callID = callFrom, id
		return nil
	}
	err := rejectCallWith(context.Background(), networkid.MessageID("fake:15550100002@s.whatsapp.net:15550100002@s.whatsapp.net:call-3EB0ABCDEF"), reject)
	require.NoError(t, err)
	assert.Equal(t, types.NewJID("15550100002", types.DefaultUserServer), from)
	assert.Equal(t, "3EB0ABCDEF", callID)
}

func TestAMessageThatIsNotACallLineIsNeverRejected(t *testing.T) {
	reject := func(context.Context, types.JID, string) error {
		t.Fatal("rejected something that is no call")
		return nil
	}
	for _, id := range []string{
		"15550100002@s.whatsapp.net:15550100002@s.whatsapp.net:3EB0ABCDEF",
		"fake:15550100002@s.whatsapp.net:15550100002@s.whatsapp.net:idchange-5",
		"fake:15550100002@s.whatsapp.net:15550100002@s.whatsapp.net:call-",
		"fake:nonsense:call-1",
		"",
	} {
		assert.Error(t, rejectCallWith(context.Background(), networkid.MessageID(id), reject), id)
	}
}

func TestARefusedRejectIsReturned(t *testing.T) {
	want := errors.New("not connected")
	err := rejectCallWith(context.Background(), "fake:1@s.whatsapp.net:1@s.whatsapp.net:call-x", func(context.Context, types.JID, string) error { return want })
	assert.ErrorIs(t, err, want)
}
