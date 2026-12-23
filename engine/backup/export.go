package backup

import (
	"slices"
	"strings"

	"pigeon/engine/store"
)

// The store hands over plain rows; these make the wire structs of a piece from them.

func wireChats(rows []store.ChatRow) []pchat {
	var out []pchat
	for _, c := range rows {
		out = append(out, pchat{ID: c.ID, Name: c.Name, Network: c.Network, AccountID: c.AccountID, IsGroup: c.IsGroup})
	}
	return out
}

func wireMessage(m store.MessageRow) dbMsg {
	out := dbMsg{chat: m.ChatID, pmsg: pmsg{
		ID: m.ID, SenderID: m.SenderID, SenderName: m.SenderName, Body: m.Body, TS: m.TimestampMS, FromMe: m.FromMe,
		ReplyTo: m.ReplyTo, ReplyGone: m.ReplyGone, Edited: m.Edited, Unsent: m.Unsent, Timed: m.Timed, ExpiresMS: m.ExpiresMS,
	}}
	if m.Media != nil {
		out.Media = &pmedia{Kind: m.Media.Kind, Name: m.Media.Name, MIME: m.Media.MIME, Size: m.Media.Size,
			Width: m.Media.Width, Height: m.Media.Height, DurationMS: m.Media.DurationMS}
		out.path = m.Media.Path
	}
	for _, r := range m.Reactions {
		out.Reactions = append(out.Reactions, preaction{EventID: r.EventID, SenderID: r.SenderID, SenderName: r.SenderName,
			Emoji: r.Emoji, FromMe: r.FromMe, TS: r.TimestampMS})
	}
	return out
}

// wireLinks labels each group of chats on one person with its smallest link key,
// the same on every link of the group.
func wireLinks(rows []store.LinkRow) []plink {
	groups := map[int64][]store.LinkRow{}
	for _, l := range rows {
		groups[l.Person] = append(groups[l.Person], l)
	}
	var out []plink
	for _, g := range groups {
		label := ""
		for _, l := range g {
			if k := linkKey(l.Network, l.ChatID); label == "" || k < label {
				label = k
			}
		}
		for _, l := range g {
			out = append(out, plink{Network: l.Network, ChatID: l.ChatID, Group: label,
				Name: l.Name, PicNetwork: l.PicNetwork, PicChat: l.PicChat})
		}
	}
	slices.SortFunc(out, func(a, b plink) int {
		return strings.Compare(linkKey(a.Network, a.ChatID), linkKey(b.Network, b.ChatID))
	})
	return out
}

// organising fills in what the owner pinned, snoozed and scheduled. The store's
// answer replaces the backup's: an unpinned chat stays unpinned. A store with no
// chats at all (a new install that has not restored yet) leaves the backup's.
func (r *runner) organising(app *appPiece, prior appPiece, rows store.AppRows, fresh bool) {
	var pins []ppin
	for _, p := range rows.Pins {
		pins = append(pins, ppin{Network: p.Network, ChatID: p.ChatID})
	}
	var snoozes []psnooze
	for _, n := range rows.Snoozes {
		snoozes = append(snoozes, psnooze{Network: n.Network, ChatID: n.ChatID, UntilMS: n.UntilMS, Woken: n.Woken, Reminded: n.Reminded})
	}
	var scheduled []pscheduled
	for _, m := range rows.Scheduled {
		scheduled = append(scheduled, pscheduled{ID: m.ID, Network: m.Network, ChatID: m.ChatID, Body: m.Body,
			SendAtMS: m.SendAtMS, State: m.State, Detail: m.Detail, Notified: m.Notified, CreatedMS: m.CreatedMS})
	}
	var folders []pfolder
	for _, f := range rows.Folders {
		folders = append(folders, wireFolder(f))
	}
	if fresh && len(pins)+len(snoozes)+len(scheduled)+len(folders) == 0 {
		pins, snoozes, scheduled, folders = prior.Pins, prior.Snoozes, prior.Scheduled, prior.Folders
	}
	app.Pins, app.Snoozes, app.Scheduled, app.Folders = pins, snoozes, scheduled, folders
}

func wireFolder(f store.FolderRow) pfolder {
	out := pfolder{Name: f.Name, Icon: f.Icon, Rules: pfolderRules{Networks: f.Rules.Networks, GroupsOnly: f.Rules.GroupsOnly,
		UnreadOnly: f.Rules.UnreadOnly, Requests: f.Rules.Requests, ExcludeMuted: f.Rules.ExcludeMuted}}
	for _, p := range f.People {
		person := pfolderPerson{Excluded: p.Excluded}
		for _, c := range p.Chats {
			person.Chats = append(person.Chats, pref{Network: c.Network, ChatID: c.ChatID})
		}
		out.People = append(out.People, person)
	}
	return out
}
