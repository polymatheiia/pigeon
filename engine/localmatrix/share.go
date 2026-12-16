package localmatrix

import (
	"net/url"
	"regexp"
	"strings"
)

var (
	// markdownLink is what the library's HTML-to-text conversion makes of a link.
	markdownLink = regexp.MustCompile(`\[([^\]]*)\]\(([^)]*)\)`)
	blankLines   = regexp.MustCompile(`\n{3,}`)
)

// shareText returns the text of a message that shares a post, reel or link, and
// whether the message is one. raw is the event's content as the connector sent
// it: a share carries "external_url". The text is the connector's caption, with
// the markup the conversion left in it taken out, and the link once at the end.
// Only an http or https link is kept, without its query: the page it names needs
// none of it, and it often carries tracking. A share whose link is not usable
// keeps its caption alone.
func shareText(raw map[string]any, body string) (string, bool) {
	target, ok := raw["external_url"].(string)
	if !ok || target == "" {
		return "", false
	}
	link := cleanLink(target)
	text := markdownLink.ReplaceAllString(body, "$1")
	lines := strings.Split(text, "\n")
	kept := lines[:0]
	for _, line := range lines {
		line = strings.TrimSpace(strings.TrimPrefix(strings.TrimSpace(line), ">"))
		// The line that is only the share's own link is put back once, cleaned.
		bare := strings.TrimSuffix(strings.TrimPrefix(line, "<"), ">")
		if bare == strings.TrimSpace(target) || (link != "" && cleanLink(bare) == link) {
			continue
		}
		kept = append(kept, line)
	}
	text = strings.ReplaceAll(strings.Join(kept, "\n"), "**", "")
	text = strings.TrimSpace(blankLines.ReplaceAllString(text, "\n\n"))
	if link != "" {
		if text != "" {
			text += "\n\n"
		}
		text += link
	}
	return text, true
}

// cleanLink returns an http or https link without its query and fragment, or "".
func cleanLink(raw string) string {
	u, err := url.Parse(strings.TrimSpace(raw))
	if err != nil || u.Host == "" || (u.Scheme != "http" && u.Scheme != "https") {
		return ""
	}
	u.RawQuery, u.Fragment, u.User = "", "", nil
	return u.String()
}
