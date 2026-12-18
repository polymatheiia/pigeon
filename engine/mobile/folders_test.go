package mobile

import (
	"testing"

	"github.com/stretchr/testify/require"
)

const anna = `{"network":"telegram","chatID":"t1","name":"Anna","preview":"hi","lastActivityMS":20,"unread":true}`
const bob = `{"network":"whatsapp1","chatID":"w1","name":"Bob","preview":"yo","lastActivityMS":10}`
const team = `{"network":"telegram","chatID":"-1","name":"Team","preview":"","lastActivityMS":5,"isGroup":true}`

func folderSession(t *testing.T) (*Session, *listener) {
	t.Helper()
	s, _, events := openFake(t)
	require.NoError(t, s.NetworkChanged("telegram", "["+anna+","+team+"]"))
	require.NoError(t, s.NetworkChanged("whatsapp1", "["+bob+"]"))
	return s, events
}

func TestFoldersThroughTheSessionAsJSON(t *testing.T) {
	s, events := folderSession(t)
	empty := viaJSON[[]object](t)(s.Folders())
	require.NotNil(t, empty)
	require.Empty(t, empty, "a list, never null")

	id, err := s.CreateFolder("Close", "heart", "")
	require.NoError(t, err)
	telegram, err := s.CreateFolder("Telegram", "", `{"networks":["telegram"],"excludeMuted":true}`)
	require.NoError(t, err)
	person, err := s.PersonOf("telegram", "t1")
	require.NoError(t, err)
	require.NotZero(t, person)
	require.NoError(t, s.AddToFolder(id, person))

	all := viaJSON[[]object](t)(s.Folders())
	require.Len(t, all, 2)
	require.EqualValues(t, id, all[0]["id"])
	require.Equal(t, "Close", all[0]["name"])
	require.Equal(t, "heart", all[0]["icon"])
	require.EqualValues(t, 1, all[0]["people"])
	require.EqualValues(t, 1, all[0]["unread"])
	require.EqualValues(t, 0, all[0]["mutedUnread"])
	require.Equal(t, object{"networks": []any{}, "groupsOnly": false, "unreadOnly": false, "requests": false, "excludeMuted": false}, all[0]["rules"],
		"every rule is there, so the app need not guess")
	require.Equal(t, []any{"telegram"}, all[1]["rules"].(object)["networks"])
	require.Equal(t, true, all[1]["rules"].(object)["excludeMuted"])
	require.EqualValues(t, 2, all[1]["people"], "Anna and the group")

	rows := viaJSON[[]object](t)(s.FolderPeople(telegram))
	require.Len(t, rows, 2)
	require.Equal(t, "Anna", rows[0]["name"])
	require.NotEmpty(t, rows[0]["members"], "rows are those of People()")
	closeRows := viaJSON[[]object](t)(s.FolderPeople(id))
	require.Len(t, closeRows, 1)

	found := false
	for _, p := range events.all() {
		found = found || p == `{"type":"organise","chatID":"","messageID":"","status":"","detail":""}`
	}
	require.True(t, found, "a change tells the app to redraw")

	require.NoError(t, s.RenameFolder(id, "Family", "star"))
	require.NoError(t, s.SetFolderRules(id, `{"groupsOnly":true}`))
	require.NoError(t, s.MoveFolder(telegram, true), "up")
	all = viaJSON[[]object](t)(s.Folders())
	require.Equal(t, "Telegram", all[0]["name"])
	require.Equal(t, "Family", all[1]["name"])
	require.Equal(t, true, all[1]["rules"].(object)["groupsOnly"])
	require.NoError(t, s.MoveFolder(telegram, false), "down")
	require.Equal(t, "Family", viaJSON[[]object](t)(s.Folders())[0]["name"])
	require.NoError(t, s.RemoveFromFolder(id, person))
	require.NoError(t, s.DeleteFolder(telegram))
	require.Len(t, viaJSON[[]object](t)(s.Folders()), 1)
}

func TestFolderCallsRefuseWhatIsWrong(t *testing.T) {
	s, _ := folderSession(t)
	_, err := s.CreateFolder(" ", "", "")
	require.Error(t, err)
	_, err = s.CreateFolder("A", "", "not json")
	require.Error(t, err)
	id, err := s.CreateFolder("A", "", "")
	require.NoError(t, err)
	_, err = s.CreateFolder("a", "", "")
	require.Error(t, err, "the name is taken")
	require.Error(t, s.AddToFolder(id, 0), "a group has no person")
	require.Error(t, s.AddToFolder(99, 1))
	require.Error(t, s.DeleteFolder(99))
	require.Error(t, s.SetFolderRules(id, "{"))
	_, err = s.FolderPeople(99)
	require.Error(t, err)
}

func TestAGroupIsAddedToAFolderByItsChat(t *testing.T) {
	s, _ := folderSession(t)
	id, err := s.CreateFolder("Family", "", "")
	require.NoError(t, err)
	require.NoError(t, s.AddChatToFolder(id, "telegram", "-1"))
	rows := viaJSON[[]object](t)(s.FolderPeople(id))
	require.Len(t, rows, 1)
	require.Equal(t, "Team", rows[0]["name"])
	require.EqualValues(t, 1, viaJSON[[]object](t)(s.Folders())[0]["people"])
	require.NoError(t, s.AddChatToFolder(id, "telegram", "t1"), "a chat with a person adds the person")
	require.Len(t, viaJSON[[]object](t)(s.FolderPeople(id)), 2)
	require.NoError(t, s.RemoveChatFromFolder(id, "telegram", "-1"))
	require.Len(t, viaJSON[[]object](t)(s.FolderPeople(id)), 1)
	require.Error(t, s.AddChatToFolder(99, "telegram", "-1"))
}

func TestAFolderCannotBeNamedAll(t *testing.T) {
	s, _ := folderSession(t)
	_, err := s.CreateFolder(" All ", "", "")
	require.Error(t, err)
	id, err := s.CreateFolder("Work", "", "")
	require.NoError(t, err)
	require.Error(t, s.RenameFolder(id, "ALL", ""))
}
