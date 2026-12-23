package mobile

import (
	"testing"

	"github.com/stretchr/testify/require"

	"pigeon/engine/fakenet"
)

func TestLogOutThroughTheSession(t *testing.T) {
	w := newContract(t)
	w.chat("anna", fakenet.ChatSpec{Direct: true})
	w.say("anna", "a", "hello", 1_000, false)
	require.NoError(t, w.s.NetworkChanged("telegram", `[{"chatID":"t1","name":"Tom"}]`))

	ended, err := w.s.LogOut("log out and delete the chats here")
	require.NoError(t, err)
	require.True(t, ended)
	in, err := w.s.LoggedIn()
	require.NoError(t, err)
	require.False(t, in)
	chats, err := w.s.Chats()
	require.NoError(t, err)
	require.Equal(t, "[]", chats)

	require.NoError(t, w.s.ForgetNetwork("telegram"))
	people, err := w.s.People()
	require.NoError(t, err)
	require.Equal(t, "[]", people)
}
