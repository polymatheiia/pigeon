package whatsapp_test

import (
	"testing"

	"github.com/stretchr/testify/require"
)

// People and groups are end-to-end encrypted. Meta's assistants and channels
// are read by the company.
func TestWhichChatsAreEndToEndEncrypted(t *testing.T) {
	for chat, want := range map[string]bool{
		"48111@s.whatsapp.net":          true,
		"777@lid":                       true,
		"120363000000000001@g.us":       true,
		"13135550002@s.whatsapp.net":    false,
		"867051314767696@bot":           false,
		"120363000000000002@newsletter": false,
		"unreadable":                    false,
	} {
		a := newAccount(t, "whatsapp1")
		a.net.Deliver(chat, "m0", "bob", "hi")
		a.onlyChatID(t)
		chats, err := a.e.Chats(ctx)
		require.NoError(t, err)
		require.Equal(t, want, chats[0].Encrypted, chat)
	}
}
