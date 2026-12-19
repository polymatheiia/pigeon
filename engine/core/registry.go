package core

import (
	"cmp"
	"context"
	"errors"
	"maps"
	"slices"
	"sync"

	"unifiedmessenger/engine/store"
)

// Registry knows who is who. It keeps the chats each network last told it of,
// and the owner's links in the store, and answers from those two alone: the rows
// of the inbox, the suggestions, where a reply may go. It sits beside the store
// and not inside Messenger's engine, which only gives it Messenger's own chats.
type Registry struct {
	st *store.Store
	// local gives the chats of the networks this engine keeps in its own store.
	local func(context.Context) ([]Member, error)

	mu   sync.Mutex
	told map[string][]Member
	// linked is the chats this process has dealt with. A chat the owner unlinked is kept in the
	// store (Store.Unlinked), so a restart does not give it a person again.
	linked map[store.ChatRef]bool
}

// NewRegistry makes a registry on the store. local may be nil: then only what
// networks tell it is known.
func NewRegistry(st *store.Store, local func(context.Context) ([]Member, error)) *Registry {
	return &Registry{st: st, local: local, told: map[string][]Member{}, linked: map[store.ChatRef]bool{}}
}

// NetworkChanged replaces what the registry knows of a network's chats with chats,
// and gives each one-to-one chat it did not know a person of its own. It is the
// only place that links, so reading the rows never writes. A chat it could not
// link is tried again by the next call. Messenger's chats are not told: they are
// read from the store.
func (r *Registry) NetworkChanged(ctx context.Context, network string, chats []Member) error {
	if store.Local(network) {
		return nil
	}
	chats = slices.Clone(chats)
	var failure error
	r.mu.Lock()
	defer r.mu.Unlock()
	unlinked, err := r.st.Unlinked(ctx)
	if err != nil {
		return err
	}
	for i := range chats {
		chats[i].Network = network
		ref := chats[i].ref()
		if r.linked[ref] || unlinked[ref] {
			continue
		}
		if _, err := r.st.LinkChat(ctx, network, chats[i].ChatID, chats[i].IsGroup); err != nil {
			failure = errors.Join(failure, err)
			continue
		}
		r.linked[ref] = true
	}
	r.told[network] = chats
	return failure
}

// members is every chat the inbox shows: Messenger's from the store, the others
// as last told, in no order.
func (r *Registry) members(ctx context.Context) ([]Member, error) {
	var members []Member
	if r.local != nil {
		own, err := r.local(ctx)
		if err != nil {
			return nil, err
		}
		members = own
	}
	r.mu.Lock()
	defer r.mu.Unlock()
	for _, network := range slices.Sorted(maps.Keys(r.told)) {
		members = append(members, r.told[network]...)
	}
	return members, nil
}

// Rows returns the inbox, one row per person, newest first.
func (r *Registry) Rows(ctx context.Context) ([]PersonRow, error) {
	members, err := r.members(ctx)
	if err != nil {
		return nil, err
	}
	links, err := r.st.PersonOfAll(ctx)
	if err != nil {
		return nil, err
	}
	profiles, err := r.st.PersonProfiles(ctx)
	if err != nil {
		return nil, err
	}
	organised, err := r.st.OrganiseByPerson(ctx)
	if err != nil {
		return nil, err
	}
	return orderRows(buildRows(members, links, profiles), organised), nil
}

// orderRows is the one order of the inbox: rows with a snooze that ended first, then pinned
// ones, then the rest, each newest first. A woken row counts as active when its snooze was due,
// if that is later than its last message. Rows that tie keep the order they came in.
func orderRows(rows []PersonRow, organised store.PersonOrganise) []PersonRow {
	pinnedPeople := map[int64]bool{}
	for _, id := range organised.PinnedPeople {
		pinnedPeople[id] = true
	}
	snoozedPeople := map[int64]store.PersonSnooze{}
	for _, n := range organised.SnoozedPeople {
		snoozedPeople[n.PersonID] = n
	}
	// A row with no person (a group, a chat nobody linked) is pinned and snoozed by its chat.
	pinned := map[store.ChatRef]bool{}
	for _, c := range organised.Pinned {
		pinned[c] = true
	}
	snoozes := map[store.ChatRef]store.Snooze{}
	for _, n := range organised.Snoozed {
		snoozes[store.ChatRef{Network: n.Network, ChatID: n.ChatID}] = n
	}
	type placed struct {
		woken, pinned bool
		activity      int64
	}
	place := func(row PersonRow) (p placed) {
		p.activity = row.LastActivityMS
		var due int64
		if row.PersonID != 0 {
			p.pinned = pinnedPeople[row.PersonID]
			if n, ok := snoozedPeople[row.PersonID]; ok {
				p.woken, due = n.Woken, n.UntilMS
			}
		} else {
			for _, m := range row.Members {
				p.pinned = p.pinned || pinned[m.ref()]
				if n, ok := snoozes[m.ref()]; ok {
					p.woken = p.woken || n.Woken
					due = max(due, n.UntilMS)
				}
			}
		}
		if p.woken {
			p.activity = max(p.activity, due)
		}
		return p
	}
	slices.SortStableFunc(rows, func(a, b PersonRow) int {
		x, y := place(a), place(b)
		return cmp.Or(
			cmp.Compare(boolInt(y.woken), boolInt(x.woken)),
			cmp.Compare(boolInt(y.pinned), boolInt(x.pinned)),
			cmp.Compare(y.activity, x.activity),
		)
	})
	return rows
}

// Suggestions lists the pairs of people whose chats share a phone number (WhatsApp
// and Telegram) or a name. Groups, requests, chats with no person and pairs the
// owner dismissed are left out; so are two chats of one network.
func (r *Registry) Suggestions(ctx context.Context) ([]Suggestion, error) {
	members, err := r.members(ctx)
	if err != nil {
		return nil, err
	}
	links, err := r.st.PersonOfAll(ctx)
	if err != nil {
		return nil, err
	}
	dismissed, err := r.st.DismissedLinks(ctx)
	if err != nil {
		return nil, err
	}
	return suggest(members, links, dismissed), nil
}

// ReplyTargets lists where a reply to the person may go. A message request takes
// no reply, and an archived chat is a choice but never the default.
func (r *Registry) ReplyTargets(ctx context.Context, personID int64) (ReplyTargets, error) {
	own, err := r.st.PersonChats(ctx, personID)
	if err != nil {
		return ReplyTargets{}, err
	}
	all, err := r.members(ctx)
	if err != nil {
		return ReplyTargets{}, err
	}
	var members []Member
	for _, c := range own {
		for _, m := range all {
			if m.Network != c.Network || m.ChatID != c.ChatID {
				continue
			}
			if store.Local(m.Network) {
				if m.LastIncomingMS, err = r.st.LastIncomingMS(ctx, m.ChatID); err != nil {
					return ReplyTargets{}, err
				}
			}
			members = append(members, m)
		}
	}
	return replyTargets(members), nil
}

// CheckReplyTarget returns ErrNotTheirChat unless the chat is one of the person's.
func (r *Registry) CheckReplyTarget(ctx context.Context, personID int64, target store.ChatRef) error {
	own, err := r.st.PersonChats(ctx, personID)
	if err != nil {
		return err
	}
	if !slices.Contains(own, target) {
		return ErrNotTheirChat
	}
	return nil
}
