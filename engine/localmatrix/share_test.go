package localmatrix

import (
	"testing"

	"github.com/stretchr/testify/assert"
)

func TestShareTextNeedsAnExternalURL(t *testing.T) {
	for _, raw := range []map[string]any{nil, {}, {"external_url": ""}, {"external_url": 5}} {
		_, share := shareText(raw, "hello")
		assert.False(t, share, "%v", raw)
	}
}

func TestShareTextIsCaptionAndLink(t *testing.T) {
	raw := map[string]any{"external_url": "https://www.instagram.com/reel/abc/?igsh=tracking#x"}
	body := "**A reel**\n\ncaption text\n\n[https://www.instagram.com/reel/abc/](https://www.instagram.com/reel/abc/?igsh=tracking)"
	text, share := shareText(raw, body)
	assert.True(t, share)
	assert.Equal(t, "A reel\n\ncaption text\n\nhttps://www.instagram.com/reel/abc/", text)
}

func TestShareTextKnowsTheAutolinkForm(t *testing.T) {
	raw := map[string]any{"external_url": "https://www.instagram.com/reel/abc/?igsh=t"}
	text, _ := shareText(raw, "**Cat**\n<https://www.instagram.com/reel/abc/?igsh=t>")
	assert.Equal(t, "Cat\n\nhttps://www.instagram.com/reel/abc/", text)
}

func TestShareTextAddsTheLinkWhenTheCaptionLacksIt(t *testing.T) {
	text, _ := shareText(map[string]any{"external_url": "https://www.instagram.com/p/xyz/"}, "A post")
	assert.Equal(t, "A post\n\nhttps://www.instagram.com/p/xyz/", text)
	text, _ = shareText(map[string]any{"external_url": "https://www.instagram.com/p/xyz/"}, "")
	assert.Equal(t, "https://www.instagram.com/p/xyz/", text)
}

// Only a web link is kept: the text may be opened as one.
func TestShareTextDropsLinksThatAreNotWeb(t *testing.T) {
	for _, link := range []string{"javascript:alert(1)", "intent://x#Intent;end", "file:///etc/passwd", "instagram://media?id=1", "not a url", "https://"} {
		text, share := shareText(map[string]any{"external_url": link}, "A post")
		assert.True(t, share, link)
		assert.Equal(t, "A post", text, link)
	}
}

func TestShareTextDropsCredentialsAndQuery(t *testing.T) {
	text, _ := shareText(map[string]any{"external_url": "https://user:pw@www.instagram.com/p/x/?utm=1"}, "")
	assert.Equal(t, "https://www.instagram.com/p/x/", text)
}
