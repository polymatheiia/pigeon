package core

import (
	"errors"
	"os"
	"path/filepath"
	"strings"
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

// The text can sit deeper than the top of a line, and an error may echo a payload.
func TestNestedPayloadsAndLongErrorsAreNotLogged(t *testing.T) {
	e, _, dir := loggedIn(t)
	e.br.Log.Warn().Interface("req", map[string]any{"body": "private nested body"}).Msg("Nested object")
	e.br.Log.Warn().Interface("event", map[string]any{"content": map[string]any{"body": "private deep body"}}).Msg("Deeper")
	e.br.Log.Warn().Interface("list", []any{map[string]any{"text": "private in a list"}}).Msg("In a list")
	e.br.Log.Warn().Err(errors.New("parse failed: " + strings.Repeat("x", 400) + " private echoed words")).Msg("Long error")
	e.Close()

	logged, err := os.ReadFile(filepath.Join(dir, "engine.log"))
	require.NoError(t, err)
	assert.NotContains(t, string(logged), "private")
	for _, kept := range []string{"Nested object", "Deeper", "In a list", "Long error", "parse failed"} {
		assert.Contains(t, string(logged), kept)
	}
}
