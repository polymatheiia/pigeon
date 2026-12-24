package mobile

import (
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

type opener func(dataDir string, key, fileKey []byte, source string, l Listener) (*Session, error)

// Every kind takes its own slots and nothing else: a name of another kind would
// mix two accounts in one directory's tags.
func TestOpenTakesOnlyItsOwnSlots(t *testing.T) {
	for name, kind := range map[string]struct {
		open  opener
		slots []string
		no    []string
	}{
		"messenger": {OpenMessenger,
			[]string{"messenger2", "messenger3", "messenger4", "messenger5"},
			[]string{"", "messenger", "messenger1", "messenger6", "messenger22", "Messenger2", "instagram2"}},
		"instagram": {OpenInstagram,
			[]string{"instagram", "instagram2", "instagram3", "instagram4", "instagram5"},
			[]string{"", "instagram1", "instagram6", "instagram22", "Instagram", "messenger2"}},
		"whatsapp": {OpenWhatsApp,
			[]string{"whatsapp1", "whatsapp2", "whatsapp3", "whatsapp4", "whatsapp5"},
			[]string{"", "whatsapp", "whatsapp6", "whatsapp11", "WhatsApp1", "messenger"}},
	} {
		t.Run(name, func(t *testing.T) {
			for _, source := range kind.no {
				s, err := kind.open(t.TempDir(), make([]byte, 32), make([]byte, 32), source, nil)
				require.Error(t, err, source)
				assert.Nil(t, s)
			}
			// The real connector opens, makes no request and has nobody logged in.
			for _, source := range kind.slots {
				s, err := kind.open(t.TempDir(), make([]byte, 32), make([]byte, 32), source, nil)
				require.NoError(t, err, source)
				in, err := s.LoggedIn()
				require.NoError(t, err)
				assert.False(t, in, source)
				s.Close()
			}
		})
	}
}
