package mobile

import (
	"fmt"

	"pigeon/engine/instagram"
)

// Instagram is the source name of the first Instagram account; the others are
// instagram2 to instagram5. Each has its own directory, key and engine, and tags
// its events with its name.
const Instagram = instagram.Source

// OpenInstagram starts an engine for one Instagram account on the data in
// dataDir. source is Instagram or "instagram2" to "instagram5", and key the 32
// byte database key of that account alone; fileKey is as in Open. l may be nil.
// Nothing connects to Instagram until cookies are submitted.
func OpenInstagram(dataDir string, key, fileKey []byte, source string, l Listener) (*Session, error) {
	if source != Instagram && !isSlot(source, Instagram, 2) {
		return nil, fmt.Errorf("unknown Instagram account %q", source)
	}
	network, _, err := instagram.New()
	if err != nil {
		return nil, err
	}
	return openWith(dataDir, key, fileKey, l, network, instagram.Profile(source))
}
