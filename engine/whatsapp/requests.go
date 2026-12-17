package whatsapp

import (
	"context"
	"errors"
	"fmt"

	"go.mau.fi/mautrix-whatsapp/pkg/connector"
	"go.mau.fi/mautrix-whatsapp/pkg/waid"
	"go.mau.fi/whatsmeow/proto/waWeb"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/types"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/id"

	"unifiedmessenger/engine/localmatrix"
	enginestore "unifiedmessenger/engine/store"
)

// historyLookback is how many of a chat's newest messages in the connector's
// history tables are read to see whether the owner wrote in it.
const historyLookback = 200

// Contacts is what the request policy needs of a login. Nothing it does reaches
// the network.
type Contacts interface {
	// IsAddressBookContact says whether the person of a one-to-one chat is in the
	// owner's address book.
	IsAddressBookContact(ctx context.Context, portalID networkid.PortalID) (bool, error)
	// OwnerWroteInHistory says whether the history that the phone handed over has
	// a message of the owner's in the chat.
	OwnerWroteInHistory(ctx context.Context, portalID networkid.PortalID) (bool, error)
}

// NewRequests makes the policy that holds back a one-to-one chat with someone
// who is not a contact, until the owner accepts it. WhatsApp has no folder for
// requests, so this is what stands in for one. A group is never a request, nor
// is the owner's own chat, nor one the owner has written in. contacts returns
// what to ask for a login; nil means none can be asked, which leaves a request.
func NewRequests(br *bridgev2.Bridge, contacts func(*bridgev2.UserLogin) Contacts) localmatrix.RequestPolicy {
	return &requests{br: br, contacts: contacts}
}

type requests struct {
	br       *bridgev2.Bridge
	contacts func(*bridgev2.UserLogin) Contacts
}

var errNoLogin = errors.New("no login to ask about the chat")

func (r *requests) IsRequest(ctx context.Context, _ id.RoomID, key networkid.PortalKey, chat enginestore.Chat, ownMessageStored bool) (bool, error) {
	if chat.IsGroup || ownMessageStored {
		return false, nil
	}
	login := r.br.GetCachedUserLoginByID(key.Receiver)
	if login == nil {
		return true, errNoLogin
	}
	if isOwnChat(login, key.ID) {
		return false, nil
	}
	contacts := r.contacts(login)
	if contacts == nil {
		return true, errNoLogin
	}
	contact, err := contacts.IsAddressBookContact(ctx, key.ID)
	if err != nil {
		return true, fmt.Errorf("look in the address book: %w", err)
	} else if contact {
		return false, nil
	}
	wrote, err := contacts.OwnerWroteInHistory(ctx, key.ID)
	if err != nil {
		return true, fmt.Errorf("look in the history: %w", err)
	}
	return !wrote, nil
}

// isOwnChat says whether a chat is the owner's note to themselves. Its ID is
// the owner's number, which is the login's ID.
func isOwnChat(login *bridgev2.UserLogin, portalID networkid.PortalID) bool {
	jid, err := waid.ParsePortalID(portalID)
	if err != nil {
		return false
	}
	own := waid.MakeUserLoginID(jid)
	return own != "" && own == login.ID
}

// contactsOf is what Profile asks for a login's answers: the login's client
// when it can give them, as the fake network's does, else the real connector's.
func contactsOf(login *bridgev2.UserLogin) Contacts {
	switch client := login.Client.(type) {
	case Contacts:
		return client
	case *connector.WhatsAppClient:
		return waContacts{client}
	}
	return nil
}

// waContacts answers from the real connector's stores, which the phone filled.
type waContacts struct {
	client *connector.WhatsAppClient
}

func (c waContacts) IsAddressBookContact(ctx context.Context, portalID networkid.PortalID) (bool, error) {
	jid, err := waid.ParsePortalID(portalID)
	if err != nil {
		return false, err
	}
	device := c.client.GetStore()
	return inAddressBook(ctx, device.Contacts, device.LIDs, jid)
}

func (c waContacts) OwnerWroteInHistory(ctx context.Context, portalID networkid.PortalID) (bool, error) {
	jid, err := waid.ParsePortalID(portalID)
	if err != nil {
		return false, err
	}
	// The history is kept under the chat's JID, a number or a hidden ID.
	jids := []types.JID{jid}
	if alt, err := c.client.GetStore().GetAltJID(ctx, jid); err != nil {
		return false, fmt.Errorf("find the other ID of the chat: %w", err)
	} else if !alt.IsEmpty() {
		jids = append(jids, alt)
	}
	for _, chatJID := range jids {
		messages, err := c.client.Main.DB.Message.GetBetween(ctx, c.client.UserLogin.ID, chatJID, nil, nil, historyLookback)
		if err != nil {
			return false, fmt.Errorf("read the history: %w", err)
		} else if hasOwnMessage(messages) {
			return true, nil
		}
	}
	return false, nil
}

// hasOwnMessage says whether the owner sent one of the messages.
func hasOwnMessage(messages []*waWeb.WebMessageInfo) bool {
	for _, m := range messages {
		if m.GetKey().GetFromMe() {
			return true
		}
	}
	return false
}

// inAddressBook says whether the person is in the owner's address book, by
// their number or, for a hidden ID, the number behind it. The phone fills the
// store with the names it has for people; a name the person gave themselves is
// stored too, and does not count.
func inAddressBook(ctx context.Context, contacts store.ContactStore, lids store.LIDStore, jid types.JID) (bool, error) {
	if jid.Server == types.HiddenUserServer {
		pn, err := lids.GetPNForLID(ctx, jid)
		if err != nil {
			return false, fmt.Errorf("find the number of the person: %w", err)
		} else if !pn.IsEmpty() {
			if found, err := inAddressBook(ctx, contacts, lids, pn); err != nil || found {
				return found, err
			}
		}
	}
	info, err := contacts.GetContact(ctx, jid)
	if err != nil {
		return false, fmt.Errorf("read the contact: %w", err)
	}
	return isContact(info), nil
}

// isContact says that the owner named the person. A push name is what the
// person calls themselves, and a business name what a business does: anyone can
// set them, so they say nothing about whether the owner knows the person.
func isContact(info types.ContactInfo) bool {
	return info.FullName != "" || info.FirstName != ""
}
