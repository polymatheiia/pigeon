package mobile

import (
	"fmt"

	"pigeon/engine/whatsapp"
)

// The first two WhatsApp accounts. There is room for five, up to "whatsapp5":
// each has its own directory, key and engine, and tags its events with its name.
const (
	WhatsApp1 = "whatsapp1"
	WhatsApp2 = "whatsapp2"
)

// OpenWhatsApp starts an engine for one WhatsApp account on the data in dataDir.
// source is "whatsapp1" to "whatsapp5", and key the 32 byte database key of that
// account alone; fileKey is as in Open. l may be nil. Nothing connects to WhatsApp until the account is
// linked.
func OpenWhatsApp(dataDir string, key, fileKey []byte, source string, l Listener) (*Session, error) {
	if !isSlot(source, "whatsapp", 1) {
		return nil, fmt.Errorf("unknown WhatsApp account %q", source)
	}
	network, _, err := whatsapp.New()
	if err != nil {
		return nil, err
	}
	return openWith(dataDir, key, fileKey, l, network, whatsapp.Profile(source))
}
