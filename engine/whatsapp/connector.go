// Package whatsapp holds what is specific to WhatsApp: the connector's config,
// and the rules that sit on top of it.
package whatsapp

import (
	"fmt"

	"go.mau.fi/mautrix-whatsapp/pkg/connector"
	"gopkg.in/yaml.v3"
	"maunium.net/go/mautrix/bridgev2"
)

// New makes the WhatsApp network with upstream's example config, changed for a
// phone.
func New() (bridgev2.NetworkConnector, *connector.Config, error) {
	network := &connector.WhatsAppConnector{}
	config := &network.Config
	if err := yaml.Unmarshal([]byte(connector.ExampleConfig), config); err != nil {
		return nil, nil, fmt.Errorf("read the network config: %w", err)
	}
	// Nothing that reaches WhatsApp or a web page without the owner asking.
	// Links are shown as they were typed.
	config.URLPreviews = false
	// Status is not offered.
	config.EnableStatusBroadcast = false
	// No "online" on every keystroke.
	config.SendPresenceOnTyping = false
	// A file that WhatsApp no longer has is gone here; the phone is not asked.
	config.DirectMediaAutoRequest = false
	config.HistorySync.MediaRequests.AutoRequestMedia = false
	// No request to the main phone for older history, nor for the full history.
	config.HistorySync.BackwardsOnDemand = false
	config.HistorySync.RequestFullSync = false
	// Opening one needs the official app; the chat says so in a line of text.
	config.DisableViewOnce = true
	return network, config, nil
}
