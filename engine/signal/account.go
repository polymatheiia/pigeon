//go:build signal

package signal

import (
	"context"
	"fmt"
	"net/http"
	"sync"
	"time"

	"github.com/google/uuid"
	"go.mau.fi/mautrix-signal/pkg/signalmeow/store"
	"go.mau.fi/mautrix-signal/pkg/signalmeow/web"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/networkid"
)

// unlinkTimeout is how long the server gets to remove a refused device. The
// bridge holds its lock on the logins meanwhile.
const unlinkTimeout = 20 * time.Second

type expected struct {
	mu sync.Mutex
	id networkid.UserLoginID // guarded by mu: "" for any
}

// ExpectAccount says which account a login has to be of, "" for any. Upstream
// connects a scanned account as soon as it has its login, and its messages
// would land among the other account's: LoadUserLogin refuses it before that.
func (n *Network) ExpectAccount(id networkid.UserLoginID) {
	n.expected.mu.Lock()
	defer n.expected.mu.Unlock()
	n.expected.id = id
}

func (n *Network) refuses(id networkid.UserLoginID) bool {
	n.expected.mu.Lock()
	defer n.expected.mu.Unlock()
	return n.expected.id != "" && n.expected.id != id
}

// discard unlinks the device that the scan of another account made, and removes
// its keys. A failed unlink leaves it in that phone's list, which its owner can
// clear: the keys go either way.
func (n *Network) discard(ctx context.Context, login *bridgev2.UserLogin) error {
	aci, err := uuid.Parse(string(login.ID))
	if err != nil {
		return fmt.Errorf("parse the login ID: %w", err)
	}
	device, err := n.Store.DeviceByACI(ctx, aci)
	if err != nil || device == nil {
		return err
	}
	unlink := n.unlink
	if unlink == nil {
		unlink = unlinkDevice
	}
	ctx, cancel := context.WithTimeout(login.Log.WithContext(ctx), unlinkTimeout)
	defer cancel()
	if err = unlink(ctx, device); err != nil {
		login.Log.Err(err).Msg("Failed to unlink the refused device")
	}
	return n.Store.DeleteDevice(context.WithoutCancel(ctx), &device.DeviceData)
}

// unlinkDevice is what signalmeow's Unlink asks over its websocket, which a
// device that never connected does not have.
func unlinkDevice(ctx context.Context, device *store.Device) error {
	username, password := device.BasicAuthCreds()
	resp, err := web.SendHTTPRequest(ctx, web.APIHostname, http.MethodDelete, fmt.Sprintf("/v1/devices/%d", device.DeviceID),
		&web.HTTPReqOpt{Username: &username, Password: &password})
	defer web.CloseBody(resp)
	if err != nil {
		return err
	} else if resp.StatusCode < 200 || resp.StatusCode >= 300 {
		return fmt.Errorf("unexpected status %d", resp.StatusCode)
	}
	return nil
}
