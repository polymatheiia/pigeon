//go:build signal

package signal

import (
	"fmt"

	"go.mau.fi/mautrix-signal/pkg/connector"
	"go.mau.fi/mautrix-signal/pkg/libsignalgo"
	"gopkg.in/yaml.v3"
	"maunium.net/go/mautrix/bridgev2"
)

// New makes the Signal network with upstream's example config, changed for a
// phone.
func New() (bridgev2.NetworkConnector, *connector.SignalConfig, error) {
	network := &Network{SignalConnector: &connector.SignalConnector{}}
	config := &network.Config
	if err := yaml.Unmarshal([]byte(connector.ExampleConfig), config); err != nil {
		return nil, nil, fmt.Errorf("read the network config: %w", err)
	}
	// What the owner sees in Signal's list of linked devices.
	config.DeviceName = "Pigeon"
	// The engine writes its own line for a changed key: see keychange.go.
	config.IdentityChangeNotices = false
	// The name as the owner knows it, the contact's before the profile's.
	config.DisplaynameTemplate = `{{or .ContactName .ProfileName .PhoneNumber .Username "Unknown user"}}`
	if err := config.PostProcess(); err != nil {
		return nil, nil, fmt.Errorf("read the name template: %w", err)
	}
	return network, config, nil
}

// CheckLibrary makes a key pair, which says that libsignal is linked and works.
func CheckLibrary() error {
	pair, err := libsignalgo.GenerateIdentityKeyPair()
	if err != nil {
		return fmt.Errorf("make a key pair: %w", err)
	}
	if _, err = pair.Serialize(); err != nil {
		return fmt.Errorf("write out a key pair: %w", err)
	}
	return nil
}
