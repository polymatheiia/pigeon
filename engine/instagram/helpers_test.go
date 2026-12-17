package instagram_test

import (
	"fmt"
	"os"
	"path/filepath"
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-meta/pkg/igconnector"
	"maunium.net/go/mautrix/bridgev2/status"

	"unifiedmessenger/engine/core"
	"unifiedmessenger/engine/fakeig"
	"unifiedmessenger/engine/instagram"
	"unifiedmessenger/engine/localmatrix"
)

func igParams(display, username string) igconnector.DisplaynameParams {
	return igconnector.DisplaynameParams{DisplayName: display, Username: username}
}

// events records what an engine reports.
type events struct {
	mu   sync.Mutex
	list []localmatrix.Event
	// on, when set, sees each event as it is sunk.
	on func(localmatrix.Event)
}

func (s *events) add(e localmatrix.Event) {
	s.mu.Lock()
	s.list = append(s.list, e)
	on := s.on
	s.mu.Unlock()
	if on != nil {
		on(e)
	}
}

func (s *events) saw(match func(localmatrix.Event) bool) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	for _, e := range s.list {
		if match(e) {
			return true
		}
	}
	return false
}

func (s *events) all() []localmatrix.Event {
	s.mu.Lock()
	defer s.mu.Unlock()
	return append([]localmatrix.Event(nil), s.list...)
}

// account is the Instagram engine on a fake network.
type account struct {
	e      *core.Engine
	net    *fakeig.Network
	dir    string
	events *events
}

func openAccount(t *testing.T, dir string, net *fakeig.Network) *account {
	t.Helper()
	a := &account{net: net, dir: dir, events: &events{}}
	e, err := core.Open(ctx, core.Config{
		DataDir: dir, Key: make([]byte, 32), Network: net, Sink: a.events.add,
		Profile: instagram.Profile(), ConnectWindow: time.Millisecond, HistoryDelaySeconds: 1,
	})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	a.e = e
	return a
}

// newAccount is a logged-in account.
func newAccount(t *testing.T) *account {
	t.Helper()
	a := openAccount(t, t.TempDir(), fakeig.New())
	require.NoError(t, a.net.AddLogin(ctx))
	return a
}

// state is a connection state the way the connector reports it.
func state(event status.BridgeStateEvent, code string) status.BridgeState {
	return status.BridgeState{StateEvent: event, Error: status.BridgeStateErrorCode(code)}
}

func (a *account) waitHalted(t *testing.T, code string) {
	t.Helper()
	require.Eventually(t, func() bool {
		is, got := a.e.Halted()
		return is && got == code
	}, 5*time.Second, 10*time.Millisecond)
}

// settle returns once the engine has handled every state sent before it.
func (a *account) settle(t *testing.T) {
	t.Helper()
	sentinel := fmt.Sprintf("ig-sentinel-%d", time.Now().UnixNano())
	a.net.SetState(state(status.StateConnected, sentinel))
	require.Eventually(t, func() bool {
		return a.events.saw(func(e localmatrix.Event) bool { return e.Type == "state" && e.Detail == sentinel })
	}, 5*time.Second, 10*time.Millisecond)
}

func (a *account) recorded() bool {
	_, err := os.Stat(filepath.Join(a.dir, "halted"))
	return err == nil
}

// chat delivers a message and returns the chat it made.
func (a *account) chat(t *testing.T) string {
	t.Helper()
	a.net.Deliver("c1", "m1", "bob", "hi")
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
