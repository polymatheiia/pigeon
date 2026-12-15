package whatsapp

import (
	"context"
	"errors"
	"testing"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/whatsmeow/proto/waCommon"
	"go.mau.fi/whatsmeow/proto/waWeb"
	"go.mau.fi/whatsmeow/store"
	"go.mau.fi/whatsmeow/types"
	"google.golang.org/protobuf/proto"
)

// book is the phone's contact store, in memory. Only GetContact is used.
type book struct {
	store.ContactStore
	byJID map[types.JID]types.ContactInfo
	err   error
}

func (b *book) GetContact(_ context.Context, jid types.JID) (types.ContactInfo, error) {
	return b.byJID[jid], b.err
}

// numbers is the store of which hidden ID is which number.
type numbers struct {
	store.LIDStore
	pn  map[types.JID]types.JID
	err error
}

func (n *numbers) GetLIDForPN(context.Context, types.JID) (types.JID, error) {
	return types.JID{}, n.err
}

func (n *numbers) GetPNForLID(_ context.Context, lid types.JID) (types.JID, error) {
	return n.pn[lid], n.err
}

var (
	bob    = types.NewJID("48123456789", types.DefaultUserServer)
	bobLID = types.NewJID("98765", types.HiddenUserServer)
)

func TestPushNameDoesNotMakeAContact(t *testing.T) {
	assert.False(t, isContact(types.ContactInfo{Found: true, PushName: "Bob", BusinessName: "Bob's Shop"}))
	assert.False(t, isContact(types.ContactInfo{}))
	assert.True(t, isContact(types.ContactInfo{FullName: "Bob Smith"}))
	assert.True(t, isContact(types.ContactInfo{FirstName: "Bob"}))

	contacts := &book{byJID: map[types.JID]types.ContactInfo{bob: {Found: true, PushName: "Bob"}}}
	found, err := inAddressBook(context.Background(), contacts, &numbers{}, bob)
	require.NoError(t, err)
	assert.False(t, found)
}

func TestAddressBookIsReadByNumberOrByTheNumberBehindAHiddenID(t *testing.T) {
	ctx := context.Background()
	contacts := &book{byJID: map[types.JID]types.ContactInfo{bob: {FullName: "Bob"}}}
	lids := &numbers{pn: map[types.JID]types.JID{bobLID: bob}}

	found, err := inAddressBook(ctx, contacts, lids, bob)
	require.NoError(t, err)
	assert.True(t, found)

	found, err = inAddressBook(ctx, contacts, lids, bobLID)
	require.NoError(t, err)
	assert.True(t, found, "the hidden ID of a contact")

	// Nobody knows the number behind this hidden ID.
	found, err = inAddressBook(ctx, contacts, &numbers{}, bobLID)
	require.NoError(t, err)
	assert.False(t, found)

	// A hidden ID can be a contact by itself.
	byLID := &book{byJID: map[types.JID]types.ContactInfo{bobLID: {FirstName: "Bob"}}}
	found, err = inAddressBook(ctx, byLID, &numbers{}, bobLID)
	require.NoError(t, err)
	assert.True(t, found)
}

func TestAddressBookErrorsAreErrors(t *testing.T) {
	ctx := context.Background()
	_, err := inAddressBook(ctx, &book{err: errors.New("closed")}, &numbers{}, bob)
	require.Error(t, err)
	_, err = inAddressBook(ctx, &book{}, &numbers{err: errors.New("closed")}, bobLID)
	require.Error(t, err)
}

func TestOwnMessageInHistory(t *testing.T) {
	message := func(fromMe bool) *waWeb.WebMessageInfo {
		return &waWeb.WebMessageInfo{Key: &waCommon.MessageKey{FromMe: proto.Bool(fromMe)}}
	}
	assert.False(t, hasOwnMessage(nil))
	assert.False(t, hasOwnMessage([]*waWeb.WebMessageInfo{message(false), {}, message(false)}))
	assert.True(t, hasOwnMessage([]*waWeb.WebMessageInfo{message(false), message(true)}))
}
