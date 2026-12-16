// Package instagram holds what is specific to Instagram: the connector's
// config, and the rules that sit on top of it.
package instagram

import (
	"fmt"

	"go.mau.fi/mautrix-meta/pkg/igconnector"
	"gopkg.in/yaml.v3"
	"maunium.net/go/mautrix/bridgev2"
)

// FlowCookies is the one login flow the app uses.
const FlowCookies = igconnector.FlowIDCookies

// New makes the Instagram network with upstream's example config, changed so
// that nothing reaches Instagram that the owner did not ask for.
func New() (bridgev2.NetworkConnector, *igconnector.Config, error) {
	network := &igconnector.IGConnector{}
	config := &network.Config
	if err := yaml.Unmarshal([]byte(igconnector.ExampleConfig), config); err != nil {
		return nil, nil, fmt.Errorf("read the network config: %w", err)
	}
	// A shared post, reel or story is not fetched: the message then holds the
	// preview and the link, and the app opens the link in Instagram.
	config.DisableXMAAlways = true
	config.DisableXMABackfill = true
	// Typing needs two extra connections, and the app sends no typing.
	config.DisableTyping = true
	// Only the first page of the inbox arrives. Paging through all of it is a
	// request per page.
	config.ThreadBackfill.BatchCount = 0
	// Nothing goes through a proxy.
	config.ProxyMedia = false
	config.ProxyOther = false
	// Parses the template, which the unmarshalling above did for the old one.
	if err := config.PostProcess(); err != nil {
		return nil, nil, fmt.Errorf("read the name template: %w", err)
	}
	return network, config, nil
}
