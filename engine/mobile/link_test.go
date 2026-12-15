package mobile

import (
	"testing"

	"github.com/stretchr/testify/require"
)

func TestLinkChatThroughSession(t *testing.T) {
	s, _, _ := openFake(t)
	require.NoError(t, s.LinkChat("telegram", "42", false))
	require.NoError(t, s.LinkChat("telegram", "42", false))
	require.NoError(t, s.LinkChat("telegram", "-100", true))
	require.NoError(t, s.UnlinkChat("telegram", "42"))
}
