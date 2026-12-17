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

	empty, err := s.PersonMessages(404, 0, "")
	require.NoError(t, err)
	require.JSONEq(t, `{"messages": [], "behind": []}`, empty)

	require.NoError(t, s.LinkChats("messenger", chats[0].ID, "messenger", chats[1].ID))
	person, err := s.PersonOf("messenger", chats[0].ID)
	require.NoError(t, err)
	require.NotZero(t, person)
	other, err := s.PersonOf("messenger", chats[1].ID)
	require.NoError(t, err)
	require.Equal(t, person, other)

	payload, err := s.PersonMessages(person, 0, "")
	page := decode[struct {
		Messages []object
		Behind   []string
	}](t, payload, err)
	require.NotEmpty(t, page.Messages)

	require.NoError(t, s.MarkPersonRead(person))
	require.ElementsMatch(t, []string{"m-anna", "m-anna2"}, net.ReadReceipts())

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
	payload, err := s.People(external)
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

	_, err = s.People("not json")
	require.Error(t, err)
	empty, err := s.People("")
	require.NoError(t, err)
	require.Contains(t, empty, `"members":[`)
}
