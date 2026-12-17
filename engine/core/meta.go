package core

import (
	"fmt"
	"time"

	"go.mau.fi/mautrix-meta/pkg/connector"
	"gopkg.in/yaml.v3"
	"maunium.net/go/mautrix/bridgev2"
)

// NewMeta makes the Messenger network with upstream's example config, changed
// for a phone.
func NewMeta() (bridgev2.NetworkConnector, *connector.Config, error) {
	network := &connector.MetaConnector{}
	config := &network.Config
	if err := yaml.Unmarshal([]byte(connector.ExampleConfig), config); err != nil {
		return nil, nil, fmt.Errorf("read the network config: %w", err)
	}
	// Off by default, and history would be missing without a word.
	config.E2EEBackfill = true
	// Gentler than the default of 2s.
	config.ThreadBackfill.BatchDelay = 5 * time.Second
	// The default, set so that every conversation keeps appearing.
	config.ThreadBackfill.BatchCount = -1
	// Android restarts processes often: fewer full reconnects.
	config.CacheConnectionState = true
	return network, config, nil
}
