package core

import (
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"regexp"
	"runtime/debug"
	"strings"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"

	"pigeon/engine/fakenet"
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

	logged, err := os.ReadFile(filepath.Join(dir, logName))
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

	logged, err := os.ReadFile(filepath.Join(dir, logName))
	require.NoError(t, err)
	assert.NotContains(t, string(logged), "private")
	for _, kept := range []string{"Nested object", "Deeper", "In a list", "Long error", "parse failed"} {
		assert.Contains(t, string(logged), kept)
	}
}

// The log names nobody: a field not known to be harmless keeps only a code.
func TestLogNamesNobody(t *testing.T) {
	e, _, dir := loggedIn(t)
	e.br.Log.Warn().Str("jid", "48123456789@s.whatsapp.net").Str("a_new_field", "private words").Int64("thread_id", 100012345678901).
		Str("action", "handle remote event").Int("status_code", 418).Any("nested", map[string]any{"x": "private"}).
		Err(errors.New(`no session with 48123456789:12@s.whatsapp.net: get https://example.com/private?id=1: "private words"`)).
		Msg("Failed to decrypt 3EB0C767D26A8B4A5F12 from +48 123 456 789 in 120363012345678901@g.us")
	e.br.Log.Warn().Str("jid", "48123456789@s.whatsapp.net").Msg("Again")
	e.Close()

	data, err := os.ReadFile(filepath.Join(dir, logName))
	require.NoError(t, err)
	logged := string(data)
	for _, name := range []string{"48123456789", "123 456", "private", "100012345678901", "3EB0C767D26A8B4A5F12", "120363012345678901", "example.com"} {
		assert.NotContains(t, logged, name)
	}
	for _, kept := range []string{"Failed to decrypt #", "no session with #", "handle remote event", `"status_code":418`, "Again"} {
		assert.Contains(t, logged, kept)
	}
	codes := regexp.MustCompile(`"jid":"(#[0-9a-f]{8})"`).FindAllStringSubmatch(logged, -1)
	require.Len(t, codes, 2)
	require.Equal(t, codes[0][1], codes[1][1], "one name has one code, so lines can be matched up")
}

// A panic is of no use without its stack, which holds no text.
func TestLogKeepsAStack(t *testing.T) {
	stack := string(debug.Stack())
	line, err := json.Marshal(map[string]string{"stack": stack})
	require.NoError(t, err)
	var got map[string]string
	require.NoError(t, json.Unmarshal(newMasker().line(line), &got))
	require.Equal(t, stack, got["stack"])
}

// Logs of earlier versions name people.
func TestEarlierLogsAreRemoved(t *testing.T) {
	dir := t.TempDir()
	for _, name := range []string{"engine.log", "engine-2026-12-01T10-00-00.000.log"} {
		require.NoError(t, os.WriteFile(filepath.Join(dir, name), []byte("48123456789"), 0o600))
	}
	open(t, dir, fakenet.New(), nil).Close()
	left, err := filepath.Glob(filepath.Join(dir, "engine*.log"))
	require.NoError(t, err)
	require.Empty(t, left)
}
