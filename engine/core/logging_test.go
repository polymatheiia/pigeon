package core

import (
	"errors"
	"os"
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
)

// mautrix-meta warns with whole responses and payloads in these fields, and
// those carry message text.
func TestPayloadsAreNotLogged(t *testing.T) {
	e, _, dir := loggedIn(t)
	for _, field := range []string{"response", "data", "step_data", "block_data", "body", "response_body", "text", "content", "msg", "caption", "preview", "snippet"} {
		e.br.Log.Warn().Any(field, map[string]string{"text": "private words in " + field}).Msg("Odd " + field)
	}
	e.br.Log.Warn().Err(errors.New("plain failure")).Bytes("data", []byte("private bytes")).Int("status_code", 418).Msg("Last")
	e.Close()

	logged, err := os.ReadFile(filepath.Join(dir, "engine.log"))
	require.NoError(t, err)
	assert.NotContains(t, string(logged), "private")
	for _, kept := range []string{"Odd response_body", "Odd step_data", "plain failure", `"status_code":418`, "Last"} {
		assert.Contains(t, string(logged), kept)
	}
}
