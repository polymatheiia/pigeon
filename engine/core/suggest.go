package core

import (
	"cmp"
	"context"
	"slices"
	"strings"
	"unicode"

	"golang.org/x/text/unicode/norm"

	"unifiedmessenger/engine/store"
)

func (m Member) ref() store.ChatRef { return store.ChatRef{Network: m.Network, ChatID: m.ChatID} }

// Suggestion is a pair of chats that may be the same person. It links nothing:
// only the owner's LinkChats does, after seeing both chats.
type Suggestion struct {
	// Reason is "phone" or "name".
	Reason string `json:"reason"`
	// A and B are the chats of different people that match, each the
	// newest of its person's chats that does.
	A Member `json:"a"`
	B Member `json:"b"`
	// PersonA and PersonB are the people they belong to now.
	PersonA int64 `json:"personA"`
	PersonB int64 `json:"personB"`
}

// givesNumbers says whether a network tells the number of a contact. Messenger
// and Instagram do not, so a number on one of them is never compared.
func givesNumbers(network string) bool {
	return network == "telegram" || strings.HasPrefix(network, "whatsapp")
}

// digits keeps the digits of a phone number.
func digits(phone string) string {
	return strings.Map(func(r rune) rune {
		if r >= '0' && r <= '9' {
			return r
		}
		return -1
	}, phone)
}

// foldName makes names written differently comparable: no accents, no case,
// single spaces.
func foldName(name string) string {
	var b strings.Builder
	for _, r := range norm.NFD.String(name) {
		if !unicode.Is(unicode.Mn, r) {
			b.WriteRune(unicode.ToLower(r))
		}
	}
	return strings.Join(strings.Fields(b.String()), " ")
}

// Suggestions lists the pairs of people whose chats share a phone number (WhatsApp
// and Telegram) or a name. external are the chats of every network but Messenger,
// as for People. Groups, requests, chats with no person and pairs the owner
// dismissed are left out; so are two chats of one network.
func (e *Engine) Suggestions(ctx context.Context, external []Member) ([]Suggestion, error) {
	chats, err := e.Chats(ctx)
	if err != nil {
		return nil, err
	}
	var members []Member
	for _, c := range chats {
		members = append(members, Member{Network: store.NetworkMessenger, ChatID: c.ID, Name: c.Name, Preview: c.Preview,
			LastActivityMS: c.LastActivityMS, Unread: c.Unread, Muted: c.Muted, Request: c.Request, IsGroup: c.IsGroup})
	}
	for _, m := range external {
		if m.Network != store.NetworkMessenger {
			members = append(members, m)
		}
	}
	links, err := e.st.PersonOfAll(ctx)
	if err != nil {
		return nil, err
	}
	dismissed, err := e.st.DismissedLinks(ctx)
	if err != nil {
		return nil, err
	}
	return suggest(members, links, dismissed), nil
}

func suggest(members []Member, links map[store.ChatRef]int64, dismissed map[[2]store.ChatRef]bool) []Suggestion {
	type candidate struct {
		m      Member
		person int64
	}
	var all []candidate
	for _, m := range members {
		if person, ok := links[m.ref()]; ok && !m.IsGroup && !m.Request {
			all = append(all, candidate{m, person})
		}
	}
	// Only chats that share a number or a folded name can be a pair: group
	// them once, then look at the pairs inside each group, in the order the
	// two-loop version would have met them.
	type cand struct {
		phone, name string
	}
	keys := make([]cand, len(all))
	byPhone, byName := map[string][]int{}, map[string][]int{}
	for i, x := range all {
		if givesNumbers(x.m.Network) {
			keys[i].phone = digits(x.m.Phone)
		}
		keys[i].name = foldName(x.m.Name)
		if keys[i].phone != "" {
			byPhone[keys[i].phone] = append(byPhone[keys[i].phone], i)
		}
		if keys[i].name != "" {
			byName[keys[i].name] = append(byName[keys[i].name], i)
		}
	}
	seen := map[[2]int]bool{}
	var pairs [][2]int
	for _, groups := range []map[string][]int{byPhone, byName} {
		for _, g := range groups {
			for n, i := range g {
				for _, j := range g[n+1:] {
					if !seen[[2]int{i, j}] {
						seen[[2]int{i, j}] = true
						pairs = append(pairs, [2]int{i, j})
					}
				}
			}
		}
	}
	slices.SortFunc(pairs, func(p, q [2]int) int { return cmp.Or(cmp.Compare(p[0], q[0]), cmp.Compare(p[1], q[1])) })
	best := map[[2]int64]Suggestion{}
	for _, p := range pairs {
		x, y := all[p[0]], all[p[1]]
		if x.person == y.person || x.m.Network == y.m.Network || store.IsDismissed(dismissed, x.m.ref(), y.m.ref()) {
			continue
		}
		var reason string
		switch px, py := keys[p[0]].phone, keys[p[1]].phone; {
		case px != "" && px == py:
			reason = "phone"
		case keys[p[0]].name != "" && keys[p[0]].name == keys[p[1]].name:
			reason = "name"
		default:
			continue
		}
		a, b := x, y
		if a.person > b.person {
			a, b = b, a
		}
		s := Suggestion{Reason: reason, A: a.m, B: b.m, PersonA: a.person, PersonB: b.person}
		key := [2]int64{a.person, b.person}
		if old, ok := best[key]; !ok || betterSuggestion(s, old) {
			best[key] = s
		}
	}
	out := make([]Suggestion, 0, len(best))
	for _, s := range best {
		out = append(out, s)
	}
	slices.SortFunc(out, func(a, b Suggestion) int {
		return cmp.Or(
			cmp.Compare(b.Reason, a.Reason), // "phone" before "name"
			cmp.Compare(max(b.A.LastActivityMS, b.B.LastActivityMS), max(a.A.LastActivityMS, a.B.LastActivityMS)),
			cmp.Compare(a.PersonA, b.PersonA),
			cmp.Compare(a.PersonB, b.PersonB),
		)
	})
	return out
}

func betterSuggestion(s, old Suggestion) bool {
	if s.Reason != old.Reason {
		return s.Reason == "phone"
	}
	return max(s.A.LastActivityMS, s.B.LastActivityMS) > max(old.A.LastActivityMS, old.B.LastActivityMS)
}

// DismissSuggestion turns a suggestion down for good: the two people's chats are
// never suggested to each other again, even if one of them gets a new matching
// name or number. Only chats they have now are covered.
func (e *Engine) DismissSuggestion(ctx context.Context, a, b store.ChatRef) error {
	var chats [2][]store.ChatRef
	for i, c := range []store.ChatRef{a, b} {
		person, found, err := e.st.Person(ctx, c.Network, c.ChatID)
		if err != nil {
			return err
		} else if !found {
			return ErrNotLinkable
		}
		if chats[i], err = e.st.PersonChats(ctx, person); err != nil {
			return err
		}
	}
	for _, x := range chats[0] {
		for _, y := range chats[1] {
			if err := e.st.DismissLink(ctx, x, y); err != nil {
				return err
			}
		}
	}
	return nil
}
