package fakenet

import (
	"context"
	"slices"
	"strconv"
	"strings"

	"go.mau.fi/mautrix-meta/pkg/messagix/table"
	"go.mau.fi/mautrix-meta/pkg/metaid"
	"go.mau.fi/util/ptr"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/event"
)

var (
	_ bridgev2.UserSearchingNetworkAPI       = (*client)(nil)
	_ bridgev2.IdentifierResolvingNetworkAPI = (*client)(nil)
	_ bridgev2.GroupCreatingNetworkAPI       = (*client)(nil)
	_ bridgev2.RoomNameHandlingNetworkAPI    = (*client)(nil)
)

// chats is what Network records and scripts about finding and creating chats.
type chats struct {
	people    []Person
	searches  []string
	resolves  []string
	groups    [][]string
	renames   []string
	lookups   []string
	searchErr error
	createErr error
	// emptyGroup makes CreateGroup answer with no response and no error.
	emptyGroup bool
	renameErr  error
	onCreate   func()
}

// Person is someone a search can find.
type Person struct{ ID, Name string }

// SetPeople sets who exists on the network.
func (n *Network) SetPeople(people ...Person) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.chats.people = people
}

// Searches returns the queries that reached the network.
func (n *Network) Searches() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.chats.searches)
}

// Resolves returns the people a one-to-one chat was asked for.
func (n *Network) Resolves() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.chats.resolves)
}

// Groups returns the members of each group creation that reached the network.
func (n *Network) Groups() [][]string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.chats.groups)
}

// Renames returns the chat names that reached the network.
func (n *Network) Renames() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.chats.renames)
}

// Lookups returns the people mautrix-meta would have asked the network about,
// which it does for those without a name.
func (n *Network) Lookups() []string {
	n.mu.Lock()
	defer n.mu.Unlock()
	return slices.Clone(n.chats.lookups)
}

// FailSearches makes searches fail with a given error.
func (n *Network) FailSearches(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.chats.searchErr = err
}

// EmptyGroupAnswer makes CreateGroup answer with nothing at all, no error
// either, which the real network does not do.
func (n *Network) EmptyGroupAnswer() {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.chats.emptyGroup = true
}

// FailCreates makes creating a chat or a group fail with a given error.
func (n *Network) FailCreates(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.chats.createErr = err
}

// FailRenames makes renaming fail with a given error.
func (n *Network) FailRenames(err error) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.chats.renameErr = err
}

// OnCreate runs f during each creation of a chat or a group, after the request
// reached the network and before the answer.
func (n *Network) OnCreate(f func()) {
	n.mu.Lock()
	defer n.mu.Unlock()
	n.chats.onCreate = f
}

func (c *client) SearchUsers(_ context.Context, query string) ([]*bridgev2.ResolveIdentifierResponse, error) {
	c.n.mu.Lock()
	defer c.n.mu.Unlock()
	c.n.chats.searches = append(c.n.chats.searches, query)
	if c.n.chats.searchErr != nil {
		return nil, c.n.chats.searchErr
	}
	var found []*bridgev2.ResolveIdentifierResponse
	for _, p := range c.n.chats.people {
		if strings.Contains(strings.ToLower(p.Name), strings.ToLower(query)) {
			found = append(found, &bridgev2.ResolveIdentifierResponse{
				UserID:   networkid.UserID(p.ID),
				UserInfo: &bridgev2.UserInfo{Name: ptr.Ptr(p.Name)},
			})
		}
	}
	return found, nil
}

// created records a creation and returns how it goes.
func (c *client) created(record func()) error {
	c.n.mu.Lock()
	record()
	hook, err := c.n.chats.onCreate, c.n.chats.createErr
	c.n.mu.Unlock()
	if hook != nil {
		hook()
	}
	return err
}

func (c *client) ResolveIdentifier(_ context.Context, identifier string, createChat bool) (*bridgev2.ResolveIdentifierResponse, error) {
	err := c.created(func() { c.n.chats.resolves = append(c.n.chats.resolves, identifier) })
	if err != nil {
		return nil, err
	}
	resp := &bridgev2.ResolveIdentifierResponse{UserID: networkid.UserID(identifier)}
	if createChat {
		c.n.mu.Lock()
		direct := c.n.variant.DirectType
		c.n.mu.Unlock()
		if direct == 0 {
			direct = table.ENCRYPTED_OVER_WA_ONE_TO_ONE
		}
		resp.Chat = &bridgev2.CreateChatResponse{
			PortalKey:  networkid.PortalKey{ID: networkid.PortalID(identifier), Receiver: c.login.ID},
			PortalInfo: c.chatInfo(direct, identifier),
		}
	}
	return resp, nil
}

func (c *client) CreateGroup(ctx context.Context, params *bridgev2.GroupCreateParams) (*bridgev2.CreateChatResponse, error) {
	members := make([]string, len(params.Participants))
	for i, p := range params.Participants {
		members[i] = string(p)
	}
	var number int
	var empty bool
	err := c.created(func() {
		c.n.chats.groups = append(c.n.chats.groups, members)
		number = len(c.n.chats.groups)
		empty = c.n.chats.emptyGroup
	})
	if err != nil || empty {
		return nil, err
	}
	// As mautrix-meta does when the chat has not arrived by itself. It takes no
	// name.
	return &bridgev2.CreateChatResponse{
		PortalKey:  networkid.PortalKey{ID: networkid.PortalID("group-" + strconv.Itoa(number))},
		PortalInfo: c.chatInfo(table.GROUP_THREAD, members...),
	}, nil
}

// chatInfo describes a new chat as mautrix-meta's minimal information does.
func (c *client) chatInfo(threadType table.ThreadType, others ...string) *bridgev2.ChatInfo {
	members := &bridgev2.ChatMemberList{MemberMap: bridgev2.ChatMemberMap{}}
	members.MemberMap.Set(bridgev2.ChatMember{EventSender: bridgev2.EventSender{IsFromMe: true, Sender: selfID, SenderLogin: loginID}})
	for _, other := range others {
		members.MemberMap.Set(bridgev2.ChatMember{
			EventSender: bridgev2.EventSender{Sender: networkid.UserID(other)},
			Membership:  event.MembershipJoin,
		})
	}
	roomType := database.RoomTypeDefault
	if threadType.IsOneToOne() {
		roomType = database.RoomTypeDM
		members.OtherUserID = networkid.UserID(others[0])
		members.IsFull = true
	}
	return &bridgev2.ChatInfo{
		Members:     members,
		Type:        &roomType,
		CanBackfill: true,
		ExtraUpdates: func(_ context.Context, portal *bridgev2.Portal) bool {
			portal.Metadata.(*metaid.PortalMetadata).ThreadType = threadType
			return true
		},
	}
}

func (c *client) HandleMatrixRoomName(_ context.Context, msg *bridgev2.MatrixRoomName) (bool, error) {
	c.n.mu.Lock()
	defer c.n.mu.Unlock()
	c.n.chats.renames = append(c.n.chats.renames, msg.Content.Name)
	if c.n.chats.renameErr != nil {
		return false, c.n.chats.renameErr
	}
	return true, nil
}
