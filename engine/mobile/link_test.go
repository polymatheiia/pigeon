package mobile

import (
	"testing"

	"encoding/json"

	"github.com/stretchr/testify/require"

	"unifiedmessenger/engine/fakenet"
)

func TestLinkChatThroughSession(t *testing.T) {
	s, _, _ := openFake(t)
	require.NoError(t, s.LinkChat("telegram", "42", false))
	require.NoError(t, s.LinkChat("telegram", "42", false))
	require.NoError(t, s.LinkChat("telegram", "-100", true))
	require.NoError(t, s.UnlinkChat("telegram", "42"))
}

func TestLinkedChatsReadAsOneThroughSession(t *testing.T) {
	s, net, _ := openFake(t)
	require.NoError(t, net.AddLogin(t.Context()))
	for _, name := range []string{"anna", "anna2"} {
		net.AddChat(name, fakenet.ChatSpec{Direct: true})
		net.Deliver(name, "m-"+name, "them", "hi "+name)
	}
	var chats []struct{ ID, Name string }
	require.NoError(t, json.Unmarshal([]byte(must(t, s.Chats)), &chats))
	require.Len(t, chats, 2)

	require.NoError(t, s.LinkChats("messenger", chats[0].ID, "messenger", chats[1].ID))
	person, err := s.PersonOf("messenger", chats[0].ID)
	require.NoError(t, err)
	require.NotZero(t, person)
	other, err := s.PersonOf("messenger", chats[1].ID)
	require.NoError(t, err)
	require.Equal(t, person, other)

	require.NoError(t, s.SplitChat("messenger", chats[1].ID))
	other, err = s.PersonOf("messenger", chats[1].ID)
	require.NoError(t, err)
	require.NotEqual(t, person, other)
}

func must(t *testing.T, f func() (string, error)) string {
	t.Helper()
	out, err := f()
	require.NoError(t, err)
	return out
}

func TestPeopleThroughSessionMergesTheAppsChats(t *testing.T) {
	s, net, _ := openFake(t)
	require.NoError(t, net.AddLogin(t.Context()))
	net.AddChat("anna", fakenet.ChatSpec{Direct: true})
	net.Deliver("anna", "m1", "them", "hi")
	var chats []struct{ ID string }
	require.NoError(t, json.Unmarshal([]byte(must(t, s.Chats)), &chats))
	require.NoError(t, s.LinkChat("telegram", "t1", false))
	require.NoError(t, s.LinkChats("messenger", chats[0].ID, "telegram", "t1"))

	external := `[{"network":"telegram","chatID":"t1","name":"Anna","preview":"tg","lastActivityMS":4102444800000,"unread":false,"muted":true}]`
	require.NoError(t, s.NetworkChanged("telegram", external))
	payload, err := s.People()
	rows := decode[[]struct {
		PersonID int64
		Preview  string
		Unread   bool
		Muted    bool
		Members  []object
	}](t, payload, err)
	require.Len(t, rows, 1)
	require.NotZero(t, rows[0].PersonID)
	require.Equal(t, "tg", rows[0].Preview)
	require.True(t, rows[0].Unread, "the Messenger chat is unread")
	require.False(t, rows[0].Muted)
	require.Len(t, rows[0].Members, 2)
	// The app reads the picture and the default target by these exact names.
	require.Contains(t, payload, `"picture":{"network":"telegram","chatID":"t1"}`)

	require.Error(t, s.NetworkChanged("telegram", "not json"))
	require.NoError(t, s.NetworkChanged("telegram", ""))
	empty, err := s.People()
	require.NoError(t, err)
	require.Contains(t, empty, `"members":[`)
}

func TestSuggestionsAndReplyTargetsThroughSession(t *testing.T) {
	s, net, _ := openFake(t)
	require.NoError(t, net.AddLogin(t.Context()))
	net.AddChat("anna", fakenet.ChatSpec{Direct: true})
	net.AddChat("bob", fakenet.ChatSpec{Direct: true})
	net.Deliver("anna", "m1", "them", "hi")
	net.Deliver("bob", "m2", "them", "hi")
	var chats []struct{ ID, Name string }
	require.NoError(t, json.Unmarshal([]byte(must(t, s.Chats)), &chats))
	require.NoError(t, s.LinkChat("telegram", "t1", false))
	name := chats[0].Name
	external := `[{"network":"telegram","chatID":"t1","name":"` + name + `","lastIncomingMS":4102444800000}]`

	require.NoError(t, s.NetworkChanged("telegram", external))
	payload, err := s.Suggestions()
	got := decode[[]struct {
		Reason string
		A, B   struct{ Network, ChatID string }
	}](t, payload, err)
	require.Len(t, got, 1)
	require.Equal(t, "name", got[0].Reason)
	require.NoError(t, s.NetworkChanged("telegram", ""))
	empty, err := s.Suggestions()
	require.NoError(t, err)
	require.Equal(t, "[]", empty)
	require.NoError(t, s.NetworkChanged("telegram", external))

	person, err := s.PersonOf("telegram", "t1")
	require.NoError(t, err)
	payload, err = s.ReplyTargets(person)
	targets := decode[struct {
		Default struct{ Network, ChatID string }
		Choices []object
	}](t, payload, err)
	require.Equal(t, "telegram", targets.Default.Network)
	require.Contains(t, payload, `"default":{"network":"telegram","chatID":"t1"}`)
	require.Len(t, targets.Choices, 1)

	require.NoError(t, s.CheckReplyTarget(person, "telegram", "t1"))
	require.Error(t, s.CheckReplyTarget(person, "messenger", chats[0].ID))
	_, err = s.SendToPerson(person, "messenger", chats[1].ID, "wrong")
	require.Error(t, err)
	require.Empty(t, net.Sent())

	require.NoError(t, s.DismissSuggestion(got[0].A.Network, got[0].A.ChatID, got[0].B.Network, got[0].B.ChatID))
	payload, err = s.Suggestions()
	require.NoError(t, err)
	require.Equal(t, "[]", payload)
}

func TestProfilePictureThroughSession(t *testing.T) {
	s, net, _ := openFake(t)
	require.NoError(t, net.AddLogin(t.Context()))
	net.SetAvatar("anna-id", []byte("png"))
	net.AddChat("anna", fakenet.ChatSpec{Direct: true, Peer: "anna-id"})
	net.Deliver("anna", "m1", "anna-id", "hi")
	var chats []struct{ ID string }
	require.NoError(t, json.Unmarshal([]byte(must(t, s.Chats)), &chats))
	path, err := s.ProfilePicture(chats[0].ID)
	require.NoError(t, err)
	require.NotEmpty(t, path)
	_, err = s.ProfilePicture("!unknown:chat")
	require.Error(t, err)
}

func TestPersonNameAndPictureThroughSession(t *testing.T) {
	s, net, _ := openFake(t)
	require.NoError(t, net.AddLogin(t.Context()))
	net.AddChat("anna", fakenet.ChatSpec{Direct: true})
	net.Deliver("anna", "m1", "them", "hi")
	var chats []struct{ ID string }
	require.NoError(t, json.Unmarshal([]byte(must(t, s.Chats)), &chats))
	person, err := s.PersonOf("messenger", chats[0].ID)
	require.NoError(t, err)
	require.NoError(t, s.SetPersonName(person, "Anna K"))
	require.NoError(t, s.SetPersonPicture(person, "messenger", chats[0].ID))
	require.Error(t, s.SetPersonPicture(person, "telegram", "t9"))

	payload, err := s.People()
	rows := decode[[]struct {
		Name    string
		Picture struct{ Network, ChatID string }
	}](t, payload, err)
	require.Equal(t, "Anna K", rows[0].Name)
	require.Equal(t, chats[0].ID, rows[0].Picture.ChatID)
	require.NoError(t, s.SetPersonPicture(person, "", ""))
}

func TestTheAppToldOfNetworksIsRememberedAndNeedsNoChatListPerCall(t *testing.T) {
	s, net, _ := openFake(t)
	require.NoError(t, net.AddLogin(t.Context()))
	net.AddChat("anna", fakenet.ChatSpec{Direct: true})
	net.Deliver("anna", "m1", "them", "hi")
	var chats []struct{ ID, Name string }
	require.NoError(t, json.Unmarshal([]byte(must(t, s.Chats)), &chats))

	require.NoError(t, s.NetworkChanged("telegram", `[{"chatID":"t1","name":"`+chats[0].Name+`","preview":"tg","lastActivityMS":4102444800000,"lastIncomingMS":4102444800000}]`))
	require.NoError(t, s.NetworkChanged("whatsapp1", `[{"chatID":"w1","name":"Bob","lastActivityMS":4102444700000}]`))

	payload, err := s.People()
	rows := decode[[]struct {
		PersonID int64
		Preview  string
		Members  []object
	}](t, payload, err)
	require.Len(t, rows, 3)
	require.Equal(t, "tg", rows[0].Preview)
	require.NotZero(t, rows[0].PersonID, "told chats are linked")

	payload, err = s.Suggestions()
	require.NoError(t, err)
	require.Contains(t, payload, `"reason":"name"`)

	payload, err = s.ReplyTargets(rows[0].PersonID)
	require.NoError(t, err)
	require.Contains(t, payload, `"default":{"network":"telegram","chatID":"t1"}`)

	require.Error(t, s.NetworkChanged("telegram", "not json"))
	require.NoError(t, s.NetworkChanged("telegram", ""))
	payload, err = s.People()
	rows = decode[[]struct {
		PersonID int64
		Preview  string
		Members  []object
	}](t, payload, err)
	require.Len(t, rows, 2, "an empty list takes the network's chats away")
}
