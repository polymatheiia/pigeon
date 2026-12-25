// Package mobile is the engine as the app sees it: strings, JSON and the key
// bytes only, so that gomobile can bind it.
package mobile

import (
	"bytes"
	"cmp"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"sync"
	"sync/atomic"
	"time"

	"go.mau.fi/mautrix-meta/pkg/messagix/useragent"
	"maunium.net/go/mautrix/bridgev2"

	"pigeon/engine/core"
	"pigeon/engine/localmatrix"
	"pigeon/engine/sealed"
	"pigeon/engine/store"
	"pigeon/engine/whatsapp"
)

// The codes that lead the engine's errors the app tells apart (see core.CodeSendRate). The app matches these, not words.
const (
	ErrCodeSendRate    = core.CodeSendRate
	ErrCodePictureRate = core.CodePictureRate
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
	// emit tells the app's listener; it does nothing without one.
	emit func(localmatrix.Event)
	// fetch is the engine's FetchMedia, where tests put another.
	fetch func(ctx context.Context, messageID string, progress func(done, total int64)) (string, error)
	// now is the clock of the progress pacing, where tests put another.
	now func() time.Time
	// backupCancel stops the backup call that runs, if one does.
	backupMu     sync.Mutex
	backupCancel context.CancelFunc
	// backupTimed is the owner's choice to keep messages that disappear in the backup.
	backupTimed atomic.Bool
}

// progressEvery is the least time between two progress events of a download.
const progressEvery = 250 * time.Millisecond

// Open starts the engine on the data in dataDir. key is the 32 byte database
// key, and fileKey the 32 byte key of the files, the one the app gives NewFiles.
// l may be nil.
func Open(dataDir string, key, fileKey []byte, l Listener) (*Session, error) {
	network, _, err := core.NewMeta()
	if err != nil {
		return nil, err
	}
	return open(dataDir, key, fileKey, l, network)
}

func open(dataDir string, key, fileKey []byte, l Listener, network bridgev2.NetworkConnector) (*Session, error) {
	return openWith(dataDir, key, fileKey, l, network, nil)
}

// openWith opens an engine of a network with its profile, which tags the events
// it sends. It is also the seam of the tests.
func openWith(dataDir string, key, fileKey []byte, l Listener, network bridgev2.NetworkConnector, profile *core.Profile) (*Session, error) {
	// Without it the engine would seal with a key the app does not have.
	if len(fileKey) != sealed.KeySize {
		return nil, errors.New("the key for files has the wrong length")
	}
	// The bytes belong to the caller again once this call returns.
	cfg := core.Config{DataDir: dataDir, Key: bytes.Clone(key), FileKey: bytes.Clone(fileKey), Network: network, Profile: profile}
	emit := func(localmatrix.Event) {}
	if l != nil {
		emit = func(event localmatrix.Event) {
			// A struct of strings cannot fail to marshal.
			payload, _ := json.Marshal(event)
			l.OnEvent(string(payload))
		}
		cfg.Sink = emit
	}
	engine, err := core.Open(context.Background(), cfg)
	if err != nil {
		return nil, err
	}
	return &Session{engine: engine, emit: emit, fetch: engine.FetchMedia, now: time.Now}, nil
}

// ctx is what every call runs in, so that what the libraries log about it is
// this account's.
func (s *Session) ctx() context.Context {
	return s.engine.Context()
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

// listJSON is toJSON for a list, which is [] and never null when empty.
func listJSON[T any](items []T, err error) (string, error) {
	return toJSON(list(items), err)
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
	return stepJSON(s.engine.StartLogin(s.ctx(), flowID))
}

// LogInAgain begins a login that ends a recorded halt and keeps the stored
// chats. See core.Engine.LogInAgain.
func (s *Session) LogInAgain(confirm, flowID string) (string, error) {
	return stepJSON(s.engine.LogInAgain(s.ctx(), confirm, flowID))
}

// LogInAgainNeeds says what LogInAgain needs after a halt with this code:
// "login", "check" if the owner has to look at the account first, or "" if a
// login does not end it.
func LogInAgainNeeds(code string) string {
	need := core.LogInAgainNeeds(code)
	for _, network := range ownLogInCodes {
		need = cmp.Or(need, network.LogInAgainNeeds(code))
	}
	return need
}

// ownLogInCodes are the profiles of the networks in this build that have login
// codes of their own.
var ownLogInCodes = []*core.Profile{whatsapp.Profile(WhatsApp1)}

// SubmitCookies takes the cookies as a JSON object and the user agent of the
// web login, and returns the next step.
func (s *Session) SubmitCookies(payload, userAgent string) (string, error) {
	cookies, err := stringMap(payload)
	if err != nil {
		return "", err
	}
	return stepJSON(s.engine.SubmitCookies(s.ctx(), cookies, userAgent))
}

// SubmitInput takes the answers as a JSON object and returns the next step.
func (s *Session) SubmitInput(payload string) (string, error) {
	input, err := stringMap(payload)
	if err != nil {
		return "", err
	}
	return stepJSON(s.engine.SubmitInput(s.ctx(), input))
}

// WaitLogin waits for the owner to enter the code that the last step showed
// on the phone, and returns the next step. It returns by itself after a few
// minutes; the app sets no timeout, as cancelling would end the login.
func (s *Session) WaitLogin() (string, error) {
	return stepJSON(s.engine.WaitLogin(s.ctx()))
}

// AccountName returns the phone number of the login as "+" and the digits, or ""
// when there is none or the account is not named by a number.
func (s *Session) AccountName() string {
	return s.engine.AccountName(s.ctx())
}

// HistorySetUp reports whether the login can load encrypted history.
func (s *Session) HistorySetUp() (bool, error) {
	return s.engine.HistorySetUp(s.ctx())
}

// Chats returns all chats as JSON, newest first.
func (s *Session) Chats() (string, error) {
	chats, err := s.engine.Chats(s.ctx())
	return listJSON(chats, err)
}

// Messages returns a page of stored messages before the one with time beforeMS
// and ID beforeID as JSON, oldest first. A zero beforeMS means the newest page;
// an empty beforeID, everything strictly older than beforeMS.
func (s *Session) Messages(chatID string, beforeMS int64, beforeID string) (string, error) {
	messages, err := s.engine.Messages(s.ctx(), chatID, beforeMS, beforeID)
	return listJSON(messages, err)
}

// Send sends a text once and returns the stored message's ID.
func (s *Session) Send(chatID, text string) (string, error) {
	return s.engine.Send(s.ctx(), chatID, text)
}

// SendFile sends the file at path once and returns the stored message's ID. kind
// is photo, video, voice, audio or file. width and height are the picture's, in
// pixels, and durationMS the recording's: zero where the app does not know them.
// It returns once the file is copied into the engine's media directory and the
// message is queued, pending: the upload runs afterwards, and the message turns
// sent or failed when it ends.
func (s *Session) SendFile(chatID, path, kind, mime, name string, width, height, durationMS int64) (string, error) {
	info := store.MediaInfo{DurationMS: max(durationMS, 0)}
	// A size has two sides: with only one there is nothing to lay out.
	if width > 0 && height > 0 {
		info.Width, info.Height = int(min(width, math.MaxInt32)), int(min(height, math.MaxInt32))
	}
	return s.engine.SendFile(s.ctx(), chatID, path, kind, mime, name, info)
}

// Retry sends a failed message again, once, and returns the ID of the new one.
func (s *Session) Retry(messageID string) (string, error) {
	return s.engine.Retry(s.ctx(), messageID)
}

// Fetch returns the path of a message's file, downloading it unless it is
// cached. While it downloads the listener gets progress events: messageID, and
// status as "done/total" in bytes, with a total of 0 while that is unknown. They
// come about four times a second at most, and the last one always does.
func (s *Session) Fetch(messageID string) (string, error) {
	var (
		mu      sync.Mutex
		last    time.Time
		sent    bool
		pending string // the newest status that was held back
	)
	send := func(status string) {
		s.emit(localmatrix.Event{Type: "progress", MessageID: messageID, Status: status})
	}
	path, err := s.fetch(s.ctx(), messageID, func(done, total int64) {
		status := fmt.Sprintf("%d/%d", done, total)
		mu.Lock()
		now := s.now()
		if sent && now.Sub(last) < progressEvery {
			pending = status
			mu.Unlock()
			return
		}
		sent, last, pending = true, now, ""
		mu.Unlock()
		send(status)
	})
	mu.Lock()
	held := pending
	mu.Unlock()
	if held != "" {
		send(held)
	}
	return path, err
}

// Cancel stops the download of a message's file. The Fetch calls for it return
// an error.
func (s *Session) Cancel(messageID string) {
	s.engine.CancelMedia(messageID)
}

// Touch records that the cached files of these messages, a JSON array of
// message IDs, were just viewed or played, so the cache keeps them longer. It
// makes no request.
func (s *Session) Touch(messageIDs string) error {
	var ids []string
	if err := json.Unmarshal([]byte(messageIDs), &ids); err != nil {
		return errors.New("expected a JSON array of strings")
	}
	return s.engine.TouchMedia(s.ctx(), ids)
}

type person struct {
	ID   string `json:"id"`
	Name string `json:"name"`
}

// Search asks the network for people matching query and returns them as JSON.
func (s *Session) Search(query string) (string, error) {
	found, err := s.engine.Search(s.ctx(), query)
	people := make([]person, 0, len(found))
	for _, p := range found {
		people = append(people, person{p.ID, p.Name})
	}
	return toJSON(people, err)
}

// StartChat opens a chat with a person a search found and returns its ID.
func (s *Session) StartChat(personID string) (string, error) {
	return s.engine.StartChat(s.ctx(), personID)
}

// GroupMaybeCreated starts the message of the error CreateGroup returns when the
// group may be on the network. It is stable, unlike the text after it.
const GroupMaybeCreated = "group-maybe-created:"

// groupError marks the failure after which asking again could make a second group.
func groupError(err error) error {
	if errors.Is(err, core.ErrGroupMaybeCreated) {
		return fmt.Errorf("%s %w", GroupMaybeCreated, err)
	}
	return err
}

// CreateGroup creates a group of people a search found. personIDs is a JSON
// array of their IDs. It returns the chat's ID.
func (s *Session) CreateGroup(name, personIDs string) (string, error) {
	var ids []string
	if err := json.Unmarshal([]byte(personIDs), &ids); err != nil {
		return "", errors.New("expected a JSON array of strings")
	}
	chatID, err := s.engine.CreateGroup(s.ctx(), name, ids)
	return chatID, groupError(err)
}

func (s *Session) MarkRead(chatID string) error {
	return s.engine.MarkRead(s.ctx(), chatID)
}

// LoadOlder fetches one page of older messages. True means there is nothing
// older.
func (s *Session) LoadOlder(chatID string) (bool, error) {
	return s.engine.LoadOlder(s.ctx(), chatID)
}

// NothingOlder says, without asking the network, that LoadOlder has nothing to
// bring. False means there may be something.
func (s *Session) NothingOlder(chatID string) (bool, error) {
	return s.engine.NothingOlder(s.ctx(), chatID)
}

// AcceptRequest accepts a message request.
func (s *Session) AcceptRequest(chatID string) error {
	return s.engine.AcceptRequest(s.ctx(), chatID)
}

// DeleteRequest deletes a message request, on the network and here.
func (s *Session) DeleteRequest(chatID string) error {
	return s.engine.DeleteRequest(s.ctx(), chatID)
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

// CancelLogin gives up a "qr" login, ending a startLogin or waitLogin that
// runs, which then fails. On the other networks it does nothing.
func (s *Session) CancelLogin() {
	s.engine.CancelLogin()
}

// HistoryState says how the history that the phone hands over after a login is
// going: "pending", "done", "failed", "none" (none will come), or "" when there
// is nothing to hand over. A change comes as the event
// {"type":"history","status":<state>}, tagged with the account's network.
func (s *Session) HistoryState() string {
	return s.engine.HistoryState()
}

// RetryHistory waits for that history again after "failed". It connects anew.
func (s *Session) RetryHistory() error {
	return s.engine.RetryHistory()
}

// LogOut ends the session on the network and removes the login, the chats and
// their files from this phone. It returns false when the network did not end
// it, so that the owner has to remove this device in its own app. See
// core.Engine.LogOut.
func (s *Session) LogOut(confirm string) (bool, error) {
	return s.engine.LogOut(s.ctx(), confirm)
}

// ForgetNetwork removes who is who, and what was organised and scheduled, for a
// network beside Messenger that the app has logged out of.
func (s *Session) ForgetNetwork(network string) error {
	return s.engine.ForgetNetwork(s.ctx(), network)
}

// LoggedIn reports whether there is a login.
func (s *Session) LoggedIn() (bool, error) {
	return s.engine.LoggedIn(s.ctx())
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
