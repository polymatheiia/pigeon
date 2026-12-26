//go:build signal

package mobile

import (
	"fmt"
	"os"
	"path/filepath"

	"github.com/skip2/go-qrcode"

	"pigeon/engine/signal"
)

// Signal is the source name of the one Signal account.
const Signal = signal.Source

func init() { ownLogInCodes = append(ownLogInCodes, signal.Profile(Signal)) }

// OpenSignal starts an engine for the Signal account on the data in dataDir, as
// OpenWhatsApp does. Nothing connects to Signal until the account is linked.
func OpenSignal(dataDir string, key, fileKey []byte, source string, l Listener) (*Session, error) {
	if source != Signal {
		return nil, fmt.Errorf("unknown Signal account %q", source)
	}
	// The history that the phone hands over is read through a temporary file. An
	// app that has not named a directory (SetTempDir) gets one in Signal's data.
	if !tempDirSet.Load() {
		tmp := filepath.Join(dataDir, "tmp")
		if err := os.MkdirAll(tmp, 0o700); err != nil {
			return nil, fmt.Errorf("create the temporary directory: %w", err)
		}
		if err := os.Setenv("TMPDIR", tmp); err != nil {
			return nil, fmt.Errorf("set the temporary directory: %w", err)
		}
	}
	network, _, err := signal.New()
	if err != nil {
		return nil, err
	}
	return openWith(dataDir, key, fileKey, l, network, signal.Profile(source))
}

// CheckSignalLibrary says whether libsignal works in this build.
func CheckSignalLibrary() error { return signal.CheckLibrary() }

// SignalQR draws the text of a "qr" login step as a PNG.
func SignalQR(text string) ([]byte, error) {
	return qrcode.Encode(text, qrcode.Medium, 768)
}
