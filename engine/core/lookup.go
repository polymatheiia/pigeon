package core

import (
	"context"
	"errors"
	"time"
)

// Looking up numbers on the network often is what an automated client does, and
// each lookup reaches it: at most lookupLimit in lookupWindow and not two within
// lookupGap, however often the app restarts.
const (
	lookupsFile  = "lookups"
	lookupLimit  = 5
	lookupWindow = time.Hour
	lookupGap    = 10 * time.Second
)

// ErrLookupLimit means numbers were looked up too often. The error says when to
// try again.
var ErrLookupLimit = errors.New("too many number lookups: try again later")

// A user search reaches the network just as a lookup does, and has no limiter in the library either.
const (
	userSearchesFile = "searches"
	userSearchLimit  = 10
	userSearchWindow = time.Hour
	userSearchGap    = 2 * time.Second
)

// ErrSearchLimit means users were searched for too often. The error says when to
// try again.
var ErrSearchLimit = errors.New("too many searches: try again later")

func (e *Engine) reserveSearch() error {
	retry, err := reserveSlot(e.cfg.DataDir, userSearchesFile, userSearchWindow, userSearchLimit, userSearchGap, e.now())
	if err != nil {
		return err
	}
	return limitError(ErrSearchLimit, retry)
}

func (e *Engine) reserveLookup() error {
	retry, err := reserveSlot(e.cfg.DataDir, lookupsFile, lookupWindow, lookupLimit, lookupGap, e.now())
	if err != nil {
		return err
	}
	return limitError(ErrLookupLimit, retry)
}

// numbers are what the searches offered, and the chats made from them. They are
// remembered while the engine runs: a search comes before every start.
type numbers struct {
	offered map[string]bool
	chats   map[string]string
}

func (e *Engine) offerNumber(personID string) {
	e.numbersMu.Lock()
	defer e.numbersMu.Unlock()
	if e.numbers.offered == nil {
		e.numbers.offered = map[string]bool{}
	}
	e.numbers.offered[personID] = true
}

func (e *Engine) offeredNumber(personID string) bool {
	e.numbersMu.Lock()
	defer e.numbersMu.Unlock()
	return e.numbers.offered[personID]
}

func (e *Engine) rememberNumberChat(personID, chatID string) {
	e.numbersMu.Lock()
	defer e.numbersMu.Unlock()
	if e.numbers.chats == nil {
		e.numbers.chats = map[string]string{}
	}
	e.numbers.chats[personID] = chatID
}

// numberChat returns the chat made from a number, if it is still stored.
func (e *Engine) numberChat(ctx context.Context, personID string) string {
	e.numbersMu.Lock()
	chatID := e.numbers.chats[personID]
	e.numbersMu.Unlock()
	if chatID == "" {
		return ""
	}
	if _, found, err := e.st.Chat(ctx, chatID); err != nil || !found {
		return ""
	}
	return chatID
}
