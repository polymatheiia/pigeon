package whatsapp

import (
	"context"
	"errors"
	"fmt"
	"strings"

	"go.mau.fi/mautrix-whatsapp/pkg/connector"
	"go.mau.fi/whatsmeow/types"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/networkid"
)

// rejectCall turns down the ring of a call with whatsmeow's RejectCall, the one call node the library sends. The
// message is the connector's line of the call, whose network ID is "fake:<chat>:<creator>:call-<call ID>". Nothing
// else of a call is ever sent: no accept, no offer. UNVERIFIED against the real service: whether declining here
// leaves the phone ringing is not known.
func rejectCall(ctx context.Context, login *bridgev2.UserLogin, messageID networkid.MessageID) error {
	client, ok := login.Client.(*connector.WhatsAppClient)
	if !ok || client.Client == nil {
		return errors.New("not a WhatsApp login")
	}
	return rejectCallWith(ctx, messageID, client.Client.RejectCall)
}

// rejectCallWith parses the line's ID and calls reject for it.
func rejectCallWith(ctx context.Context, messageID networkid.MessageID, reject func(context.Context, types.JID, string) error) error {
	parts := strings.SplitN(string(messageID), ":", 4)
	if len(parts) != 4 || parts[0] != "fake" {
		return fmt.Errorf("not the line of a call")
	}
	callID, ok := strings.CutPrefix(parts[3], "call-")
	if !ok || callID == "" {
		return fmt.Errorf("not the line of a call")
	}
	creator, err := types.ParseJID(parts[2])
	if err != nil {
		return fmt.Errorf("who called: %w", err)
	}
	return reject(ctx, creator, callID)
}
