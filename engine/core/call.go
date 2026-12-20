package core

import (
	"context"
	"errors"
	"fmt"
	"time"

	"maunium.net/go/mautrix/id"

	"unifiedmessenger/engine/localmatrix"
)

var (
	// ErrNotRinging means the message is no call that still rings, or is the owner's own.
	ErrNotRinging = errors.New("that is not a call that is ringing")
	// ErrCallOver means the call rang too long ago to be turned down.
	ErrCallOver = errors.New("that call is over")
	// ErrNoDecline means the network's calls cannot be turned down from here.
	ErrNoDecline = errors.New("calls on this network cannot be declined from here")
)

// callRingMax is how long a call is taken to ring: the network gives no sign that it ended.
const callRingMax = time.Minute

// DeclineCall turns down the call whose line is messageID, on the network, once. It returns once the network took it;
// the line then says "declined" and rings no more. A call that rang longer ago than callRingMax is over.
func (e *Engine) DeclineCall(ctx context.Context, messageID string) error {
	msg, found, err := e.st.Message(ctx, messageID)
	if err != nil {
		return fmt.Errorf("read message: %w", err)
	} else if !found {
		return ErrUnknownMessage
	}
	if msg.Call == nil || !msg.Call.Incoming || msg.FromMe {
		return ErrNotRinging
	}
	if e.now().Sub(time.UnixMilli(msg.TimestampMS)) > callRingMax {
		return ErrCallOver
	}
	p := e.cfg.Profile
	if p == nil || p.RejectCall == nil {
		return ErrNoDecline
	}
	br, err := e.bridge()
	if err != nil {
		return err
	}
	login, err := defaultLogin(ctx, br)
	if err != nil {
		return err
	}
	part, err := br.DB.Message.GetPartByMXID(ctx, id.EventID(msg.ID))
	if err != nil {
		return fmt.Errorf("find the call on the network: %w", err)
	} else if part == nil {
		return ErrUnknownMessage
	}
	if err = p.RejectCall(ctx, login, part.ID); err != nil {
		e.haltIfAccountError(err)
		return fmt.Errorf("decline the call: %w", err)
	}
	changed, err := e.st.DeclineCall(ctx, msg.ID)
	if err != nil {
		return err
	}
	if changed {
		e.sink(localmatrix.Event{Type: "message", ChatID: msg.ChatID, MessageID: msg.ID})
	}
	return nil
}
