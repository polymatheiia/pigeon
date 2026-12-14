// Package mobile is the engine as the app sees it: strings, JSON and the key
// bytes only, so that gomobile can bind it.
package mobile

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"

	"go.mau.fi/mautrix-meta/pkg/messagix/useragent"
	"maunium.net/go/mautrix/bridgev2"

	"unifiedmessenger/engine/core"
	"unifiedmessenger/engine/localmatrix"
)

// Listener gets an event as JSON when something changed. It is called from
// background threads.
type Listener interface {
	OnEvent(payload string)
}

// Session is the running engine. Calls block, so the app makes them off its
// main thread. None of them takes a timeout from the app: cancelling a login
// step would halt the engine.
type Session struct {
	engine *core.Engine
}

// Open starts the engine on the data in dataDir. key is the 32 byte database
// key. l may be nil.
func Open(dataDir string, key []byte, l Listener) (*Session, error) {
	network, _, err := core.NewMeta()
	if err != nil {
		return nil, err
	}
	return open(dataDir, key, l, network)
}

func open(dataDir string, key []byte, l Listener, network bridgev2.NetworkConnector) (*Session, error) {
	// The bytes belong to the caller again once this call returns.
	cfg := core.Config{DataDir: dataDir, Key: bytes.Clone(key), Network: network}
	if l != nil {
		cfg.Sink = func(event localmatrix.Event) {
			// A struct of strings cannot fail to marshal.
			payload, _ := json.Marshal(event)
			l.OnEvent(string(payload))
		}
	}
	engine, err := core.Open(context.Background(), cfg)
	if err != nil {
		return nil, err
	}
	return &Session{engine: engine}, nil
}

func (s *Session) Close() {
	s.engine.Close()
}

func toJSON(value any, err error) (string, error) {
	if err != nil {
		return "", err
	}
	payload, err := json.Marshal(value)
	return string(payload), err
}

// list keeps an empty list from becoming null.
func list[T any](items []T) []T {
	if items == nil {
		return []T{}
	}
	return items
}

func stepJSON(step core.Step, err error) (string, error) {
	step.Cookies, step.Fields = list(step.Cookies), list(step.Fields)
	for i := range step.Fields {
		step.Fields[i].Options = list(step.Fields[i].Options)
	}
	return toJSON(step, err)
}

// stringMap reads a JSON object of strings. The error says nothing about the
// payload, which holds cookies or the PIN.
func stringMap(payload string) (map[string]string, error) {
	var out map[string]string
	if err := json.Unmarshal([]byte(payload), &out); err != nil {
		return nil, errors.New("expected a JSON object of strings")
	}
	return out, nil
}

// StartLogin begins the only login and returns its first step.
func (s *Session) StartLogin(flowID string) (string, error) {
	return stepJSON(s.engine.StartLogin(context.Background(), flowID))
}

// SubmitCookies takes the cookies as a JSON object and the user agent of the
// web login, and returns the next step.
func (s *Session) SubmitCookies(payload, userAgent string) (string, error) {
	cookies, err := stringMap(payload)
	if err != nil {
		return "", err
	}
	return stepJSON(s.engine.SubmitCookies(context.Background(), cookies, userAgent))
}

// SubmitInput takes the answers as a JSON object and returns the next step.
func (s *Session) SubmitInput(payload string) (string, error) {
	input, err := stringMap(payload)
	if err != nil {
		return "", err
	}
	return stepJSON(s.engine.SubmitInput(context.Background(), input))
}

// HistorySetUp reports whether the login can load encrypted history.
func (s *Session) HistorySetUp() (bool, error) {
	return s.engine.HistorySetUp(context.Background())
}

// Chats returns all chats as JSON, newest first.
func (s *Session) Chats() (string, error) {
	chats, err := s.engine.Chats(context.Background())
	return toJSON(list(chats), err)
}

// Messages returns a page of stored messages older than beforeMS as JSON,
// oldest first. Zero means the newest page.
func (s *Session) Messages(chatID string, beforeMS int64) (string, error) {
	messages, err := s.engine.Messages(context.Background(), chatID, beforeMS)
	return toJSON(list(messages), err)
}

// Send sends a text once and returns the stored message's ID.
func (s *Session) Send(chatID, text string) (string, error) {
	return s.engine.Send(context.Background(), chatID, text)
}

func (s *Session) MarkRead(chatID string) error {
	return s.engine.MarkRead(context.Background(), chatID)
}

// LoadOlder fetches one page of older messages. True means there is nothing
// older.
func (s *Session) LoadOlder(chatID string) (bool, error) {
	return s.engine.LoadOlder(context.Background(), chatID)
}

// AcceptRequest accepts a message request.
func (s *Session) AcceptRequest(chatID string) error {
	return s.engine.AcceptRequest(context.Background(), chatID)
}

// DeleteRequest deletes a message request, on the network and here.
func (s *Session) DeleteRequest(chatID string) error {
	return s.engine.DeleteRequest(context.Background(), chatID)
}

// Reconnectable reports whether the engine stopped for a reason that says
// nothing about the account.
func (s *Session) Reconnectable() bool {
	return s.engine.Reconnectable()
}

// Reconnect connects once more after such a stop.
func (s *Session) Reconnect() error {
	return s.engine.Reconnect()
}

// WaitingUntil returns when the engine will connect, in unix milliseconds, or 0
// if it is not waiting for that.
func (s *Session) WaitingUntil() int64 {
	return s.engine.WaitingUntil()
}

// Halted returns why the engine stopped, or "" if it did not.
func (s *Session) Halted() string {
	_, code := s.engine.Halted()
	return code
}

// Resume starts a halted engine again. See core.Engine.Resume.
func (s *Session) Resume(confirm string) error {
	return s.engine.Resume(confirm)
}

// LoggedIn reports whether there is a login.
func (s *Session) LoggedIn() (bool, error) {
	return s.engine.LoggedIn(context.Background())
}

type brand struct {
	Brand        string `json:"brand"`
	MajorVersion string `json:"majorVersion"`
	FullVersion  string `json:"fullVersion"`
}

// ClientHints returns, as JSON, the client hints the web login has to send
// with the step's user agent: the ones the network's own requests carry.
func ClientHints() string {
	major, full := useragent.ChromeVersion, useragent.ChromeVersionFull
	// Strings and structs of strings cannot fail to marshal.
	payload, _ := json.Marshal(map[string]any{
		"brands": []brand{
			{"Not-A.Brand", "99", "99.0.0.0"},
			{"Google Chrome", major, full},
			{"Chromium", major, full},
		},
		"platform":        useragent.OSName,
		"platformVersion": useragent.OSVersion,
		"fullVersion":     full,
		"mobile":          false,
		"model":           "",
		// Upstream names no architecture; these follow its user agent.
		"architecture": "x86",
		"bitness":      64,
	})
	return string(payload)
}
