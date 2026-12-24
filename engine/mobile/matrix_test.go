package mobile

import (
	"encoding/json"
	"fmt"
	"testing"

	"github.com/stretchr/testify/require"

	"pigeon/engine/fakenet"
)

// Matrix accounts are the app's own, like Telegram's: the engine only keeps who
// is who and the folders. Its slots and room IDs, with their ! and :, have to
// work wherever another network's do.
func TestMatrixSlotsInPeopleSuggestionsAndFolders(t *testing.T) {
	s, net, _ := openFake(t)
	require.NoError(t, net.AddLogin(t.Context()))
	net.AddChat("anna", fakenet.ChatSpec{Direct: true})
	net.Deliver("anna", "m1", "them", "hi")
	var chats []struct{ ID, Name string }
	require.NoError(t, json.Unmarshal([]byte(must(t, s.Chats)), &chats))
	chatName := chats[0].Name

	const room = "!abc:example.org"
	for n, slot := range []string{"matrix", "matrix2", "matrix3", "matrix4", "matrix5"} {
		name := chatName
		if n > 0 {
			name = fmt.Sprintf("Someone %d", n)
		}
		told := `[{"network":"` + slot + `","chatID":"` + room + `","name":"` + name + `","lastIncomingMS":4102444800000}]`
		require.NoError(t, s.NetworkChanged(slot, told))
		person, err := s.PersonOf(slot, room)
		require.NoError(t, err)
		require.NotZero(t, person, slot)
	}

	// Found as maybe the same person by the name, and linked on the owner's word.
	suggestions := must(t, s.Suggestions)
	require.Contains(t, suggestions, `"reason":"name"`)
	require.Contains(t, suggestions, `"network":"matrix"`)
	require.NoError(t, s.LinkChats("messenger", chats[0].ID, "matrix", room))
	person, err := s.PersonOf("matrix", room)
	require.NoError(t, err)
	own, err := s.PersonOf("messenger", chats[0].ID)
	require.NoError(t, err)
	require.Equal(t, own, person)
	require.NoError(t, s.CheckReplyTarget(person, "matrix", room))
	targets, err := s.ReplyTargets(person)
	require.NoError(t, err)
	require.Contains(t, targets, `"network":"matrix"`)
	// The app sends on Matrix itself.
	_, err = s.SendToPerson(person, "matrix", room, "x")
	require.Error(t, err)

	folder, err := s.CreateFolder("Work", "", `{"networks":["matrix2"]}`)
	require.NoError(t, err)
	inside, err := s.FolderPeople(folder)
	require.NoError(t, err)
	require.Contains(t, inside, `"network":"matrix2"`)
	require.NotContains(t, inside, `"network":"matrix3"`)
	require.NoError(t, s.AddChatToFolder(folder, "matrix3", room))
	inside, err = s.FolderPeople(folder)
	require.NoError(t, err)
	require.Contains(t, inside, `"network":"matrix3"`)

	// A removed account leaves nothing of itself behind.
	require.NoError(t, s.ForgetNetwork("matrix2"))
	gone, err := s.PersonOf("matrix2", room)
	require.NoError(t, err)
	require.Zero(t, gone)
	require.NotContains(t, must(t, s.People), `"network":"matrix2"`)
}
