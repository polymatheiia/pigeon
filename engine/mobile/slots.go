package mobile

import (
	"fmt"
	"strings"

	"pigeon/engine/core"
)

// accountsPerKind is how many accounts of one network there is room for.
const accountsPerKind = 5

// isSlot says that source is kind followed by one digit from first to the last
// account there is room for.
func isSlot(source, kind string, first int) bool {
	n, found := strings.CutPrefix(source, kind)
	return found && len(n) == 1 && n[0] >= byte('0'+first) && n[0] <= '0'+accountsPerKind
}

// OpenMessenger starts an engine for a Messenger account beside the one Open
// starts. source is "messenger2" to "messenger5": "messenger" is Open's. The
// rest is as in OpenInstagram, and it behaves as Open's engine does.
func OpenMessenger(dataDir string, key, fileKey []byte, source string, l Listener) (*Session, error) {
	if !isSlot(source, "messenger", 2) {
		return nil, fmt.Errorf("unknown Messenger account %q", source)
	}
	network, _, err := core.NewMeta()
	if err != nil {
		return nil, err
	}
	return openWith(dataDir, key, fileKey, l, network, core.MessengerProfile(source))
}
