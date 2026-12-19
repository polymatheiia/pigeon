package core

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"time"

	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/bridgev2/simplevent"
	"maunium.net/go/mautrix/event"
	"maunium.net/go/mautrix/id"

	"unifiedmessenger/engine/localmatrix"
)

// Person is someone found by a search.
type Person struct{ ID, Name string }

var (
	// ErrUnknownPerson means no search has named the person. Asking for a chat
	// with them would make the network look them up first.
	ErrUnknownPerson = errors.New("search for this person first")
	// ErrGroupNeeds means a group was asked for without enough to make one.
	ErrGroupNeeds = errors.New("a group needs a name and at least two other people")
	// ErrCreating means a chat is being created, and only one is at a time.
	ErrCreating = errors.New("another chat is still being created")
	// ErrGroupMaybeCreated means the group may be on the network. Creating it
	// again could make a second one.
	ErrGroupMaybeCreated = errors.New("the group may exist already: check your chats before trying again")
)

const requestTimeout = time.Minute

// Search asks the network for people matching query, once. A blank query asks
// nothing. A network whose own search finds nobody may still offer a query that
// is a phone number, as a person to look up when a chat is started.
func (e *Engine) Search(ctx context.Context, query string) ([]Person, error) {
	query = strings.TrimSpace(query)
	if query == "" {
		return nil, nil
	}
	login, err := e.activeLogin(ctx)
	if err != nil {
		return nil, err
	}
	api, ok := login.Client.(bridgev2.UserSearchingNetworkAPI)
	if !ok {
		return nil, errors.New("this account cannot search")
	}
	br := login.Bridge
	ctx = br.Log.WithContext(ctx)
	requestCtx, cancel := context.WithTimeout(ctx, requestTimeout)
	defer cancel()
	if err = e.stillUp(br); err != nil {
		return nil, err
	}
	if p := e.cfg.Profile; p == nil || !p.LocalSearch {
		if err = e.reserveSearch(); err != nil {
			return nil, err
		}
	}
	results, err := api.SearchUsers(requestCtx, query)
	if err != nil {
		e.haltIfAccountError(err)
		return nil, fmt.Errorf("search: %w", err)
	}
	ctx = context.WithoutCancel(ctx)
	people := make([]Person, 0, len(results))
	for _, result := range results {
		ghost, err := br.GetGhostByID(ctx, result.UserID)
		if err != nil {
			return nil, fmt.Errorf("store person: %w", err)
		}
		name := ghost.Name
		if result.UserInfo != nil && result.UserInfo.Name != nil {
			name = *result.UserInfo.Name
		}
		if name == "" {
			continue
		}
		// A chat with them takes its name from here, and without one the network
		// would be asked for it. Only the name: an avatar would be downloaded.
		if ghost.Name == "" {
			ghost.UpdateInfo(ctx, &bridgev2.UserInfo{Name: &name})
		}
		people = append(people, Person{ID: string(result.UserID), Name: name})
	}
	if len(people) == 0 {
		if p := e.cfg.Profile; p != nil && p.Lookup != nil {
			if personID, ok := p.Lookup(query); ok {
				e.offerNumber(personID)
				people = append(people, Person{ID: personID, Name: personID})
			}
		}
	}
	return people, nil
}

// StartChat returns the one-to-one chat with a person from a search, creating an
// encrypted one if there is none. It never tries a second time by itself.
func (e *Engine) StartChat(ctx context.Context, personID string) (string, error) {
	login, err := e.activeLogin(ctx)
	if err != nil {
		return "", err
	}
	br, userID := login.Bridge, networkid.UserID(personID)
	// A number that a search offered has no one behind it yet: asking the network
	// is how it becomes a person, and is paced.
	number := e.offeredNumber(personID)
	if number {
		if chatID := e.numberChat(ctx, personID); chatID != "" {
			return chatID, nil
		}
	} else if err = knownPerson(ctx, br, userID); err != nil {
		return "", err
	}
	if chatID, err := e.directChat(ctx, login, userID); err != nil || chatID != "" {
		return chatID, err
	}
	api, ok := login.Client.(bridgev2.IdentifierResolvingNetworkAPI)
	if !ok {
		return "", errors.New("this account cannot start chats")
	}
	if !e.creating.TryLock() {
		return "", ErrCreating
	}
	defer e.creating.Unlock()
	// The creation before this one may have been of the same chat.
	if number {
		if chatID := e.numberChat(ctx, personID); chatID != "" {
			return chatID, nil
		}
	}
	if chatID, err := e.directChat(ctx, login, userID); err != nil || chatID != "" {
		return chatID, err
	}
	ctx = br.Log.WithContext(ctx)
	requestCtx, cancel := context.WithTimeout(ctx, requestTimeout)
	defer cancel()
	if err = e.stillUp(br); err != nil {
		return "", err
	}
	if number {
		if err = e.reserveLookup(); err != nil {
			return "", err
		}
	}
	resp, err := api.ResolveIdentifier(requestCtx, personID, true)
	if err != nil {
		e.haltIfAccountError(err)
		return "", fmt.Errorf("start chat: %w", err)
	}
	// The library only logs some failures, among them warnings, which halt.
	if err = e.stillUp(br); err != nil {
		return "", err
	}
	if resp == nil || resp.Chat == nil {
		return "", errors.New("start chat: the network returned no chat")
	}
	chatID, err := storeChat(context.WithoutCancel(ctx), login, resp.Chat)
	if err != nil {
		return "", err
	}
	if number {
		e.rememberNumberChat(personID, chatID)
	}
	return chatID, e.acceptStarted(context.WithoutCancel(ctx), chatID)
}

// acceptStarted takes a chat that the owner started out of the requests: where
// a policy decides what a request is, the stranger's chat it made is not one.
func (e *Engine) acceptStarted(ctx context.Context, chatID string) error {
	if !e.requestsByPolicy() {
		return nil
	}
	if chat, found, err := e.st.Chat(ctx, chatID); err != nil || !found || !chat.Request {
		return err
	}
	if err := e.st.SetRequest(ctx, chatID, false); err != nil {
		return fmt.Errorf("start chat: %w", err)
	}
	e.sink(localmatrix.Event{Type: "chat", ChatID: chatID})
	return nil
}

// CreateGroup creates an unencrypted group with people from a search. It never
// tries a second time by itself: after ErrGroupMaybeCreated only the owner can
// tell whether it may be asked for again.
func (e *Engine) CreateGroup(ctx context.Context, name string, personIDs []string) (string, error) {
	login, err := e.activeLogin(ctx)
	if err != nil {
		return "", err
	}
	br := login.Bridge
	name = strings.TrimSpace(name)
	var members []networkid.UserID
	seen := map[networkid.UserID]bool{}
	for _, personID := range personIDs {
		userID := networkid.UserID(personID)
		if !seen[userID] && !login.Client.IsThisUser(ctx, userID) {
			members = append(members, userID)
		}
		seen[userID] = true
	}
	if name == "" || len(members) < 2 {
		return "", ErrGroupNeeds
	}
	for _, userID := range members {
		if err = knownPerson(ctx, br, userID); err != nil {
			return "", err
		}
	}
	api, ok := login.Client.(bridgev2.GroupCreatingNetworkAPI)
	if !ok {
		return "", errors.New("this account cannot create groups")
	}
	if !e.creating.TryLock() {
		return "", ErrCreating
	}
	defer e.creating.Unlock()
	ctx = br.Log.WithContext(ctx)
	requestCtx, cancel := context.WithTimeout(ctx, requestTimeout)
	defer cancel()
	if err = e.stillUp(br); err != nil {
		return "", err
	}
	resp, err := api.CreateGroup(requestCtx, &bridgev2.GroupCreateParams{
		Type:         "group",
		Participants: members,
		Name:         &event.RoomNameEventContent{Name: name},
	})
	if err != nil {
		e.haltIfAccountError(err)
		// Only these say that the request never left.
		if e.neverLeft(err) {
			return "", fmt.Errorf("create group: %w", err)
		}
		return "", fmt.Errorf("%w: %w", ErrGroupMaybeCreated, err)
	}
	// The library does not answer with nothing, but there is nothing to store
	// from it if it did, and the group may exist.
	if resp == nil {
		return "", ErrGroupMaybeCreated
	}
	// From here on the group exists.
	if err = e.stillUp(br); err != nil {
		return "", fmt.Errorf("%w: %w", ErrGroupMaybeCreated, err)
	}
	ctx = context.WithoutCancel(ctx)
	chatID, err := storeChat(ctx, login, resp)
	if err != nil {
		return "", fmt.Errorf("%w: %w", ErrGroupMaybeCreated, err)
	}
	if p := e.cfg.Profile; p == nil || !p.GroupNamed {
		e.nameGroup(ctx, login, chatID, name)
	}
	return chatID, nil
}

// nameGroup gives a new group its name, once: mautrix-meta creates groups
// without one. It returns nothing, because a failure that reached the caller
// would read as a failure to create the group. The group then stays unnamed.
func (e *Engine) nameGroup(ctx context.Context, login *bridgev2.UserLogin, chatID, name string) {
	br := login.Bridge
	api, ok := login.Client.(bridgev2.RoomNameHandlingNetworkAPI)
	if !ok {
		return
	}
	portal, err := br.GetPortalByMXID(ctx, id.RoomID(chatID))
	if err != nil || portal == nil || e.stillUp(br) != nil {
		return
	}
	requestCtx, cancel := context.WithTimeout(ctx, requestTimeout)
	defer cancel()
	_, err = api.HandleMatrixRoomName(requestCtx, &bridgev2.MatrixRoomName{
		MatrixEventBase: bridgev2.MatrixEventBase[*event.RoomNameEventContent]{
			Portal:  portal,
			Content: &event.RoomNameEventContent{Name: name},
		},
	})
	if err != nil {
		e.haltIfAccountError(err)
		// Without the error, which may repeat the name.
		e.log.Warn().Msg("Failed to name the new group")
		return
	}
	br.QueueRemoteEvent(login, &simplevent.ChatInfoChange{
		EventMeta:      simplevent.EventMeta{Type: bridgev2.RemoteEventChatInfoChange, PortalKey: portal.PortalKey},
		ChatInfoChange: &bridgev2.ChatInfoChange{ChatInfo: &bridgev2.ChatInfo{Name: &name}},
	})
}

// activeLogin returns the owner's login if requests may be made with it.
func (e *Engine) activeLogin(ctx context.Context) (*bridgev2.UserLogin, error) {
	br, err := e.connected()
	if err != nil {
		return nil, err
	}
	login, err := defaultLogin(ctx, br)
	if err != nil {
		return nil, err
	}
	if login.Client == nil || !login.Client.IsLoggedIn() {
		return nil, bridgev2.ErrNotLoggedIn
	}
	return login, nil
}

// stillUp reports, right before or after a request, whether br may still be used.
func (e *Engine) stillUp(br *bridgev2.Bridge) error {
	current, err := e.bridge()
	if err == nil && current != br {
		err = ErrStarting
	}
	return err
}

func knownPerson(ctx context.Context, br *bridgev2.Bridge, userID networkid.UserID) error {
	ghost, err := br.GetExistingGhostByID(ctx, userID)
	if err != nil {
		return fmt.Errorf("find person: %w", err)
	} else if ghost == nil || ghost.Name == "" {
		return ErrUnknownPerson
	}
	return nil
}

// directChat returns the stored one-to-one chat with a person, or "".
func (e *Engine) directChat(ctx context.Context, login *bridgev2.UserLogin, userID networkid.UserID) (string, error) {
	portal, err := login.Bridge.GetDMPortal(ctx, login.ID, userID)
	if err != nil {
		return "", fmt.Errorf("find chat: %w", err)
	} else if portal == nil || portal.MXID == "" {
		return "", nil
	}
	_, found, err := e.st.Chat(ctx, string(portal.MXID))
	if err != nil || !found {
		return "", err
	}
	return string(portal.MXID), nil
}

// storeChat creates the chat here, so that it is stored before the caller hears
// of it.
func storeChat(ctx context.Context, login *bridgev2.UserLogin, chat *bridgev2.CreateChatResponse) (_ string, err error) {
	portal := chat.Portal
	if portal == nil {
		if chat.PortalKey.IsEmpty() {
			return "", errors.New("the network returned no chat")
		}
		if portal, err = login.Bridge.GetPortalByKey(ctx, chat.PortalKey); err != nil {
			return "", fmt.Errorf("find chat: %w", err)
		}
	}
	if err = portal.CreateMatrixRoom(ctx, login, chat.PortalInfo); err != nil {
		return "", fmt.Errorf("store chat: %w", err)
	}
	return string(portal.MXID), nil
}
