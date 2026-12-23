package mobile

import (
	"pigeon/engine/instagram"
)

// Instagram is the source name of the Instagram account: its directory, key and
// engine are its own, and it tags its events with this name.
const Instagram = instagram.Source

// OpenInstagram starts an engine for the Instagram account on the data in
// dataDir. key is the 32 byte database key of that account alone; fileKey is as in Open. l may be nil.
// Nothing connects to Instagram until cookies are submitted.
func OpenInstagram(dataDir string, key, fileKey []byte, l Listener) (*Session, error) {
	network, _, err := instagram.New()
	if err != nil {
		return nil, err
	}
	return openWith(dataDir, key, fileKey, l, network, instagram.Profile())
}
