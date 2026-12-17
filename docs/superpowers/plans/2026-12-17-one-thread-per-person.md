# Plan: one thread per person (milestone 4, part 1)

Source: `docs/superpowers/specs/2026-12-13-one-thread-per-person-design.md` (approved). Fakes and the emulator only; nothing on the phone.

## Already in the code
- Store has `um_person` and `um_person_chat`, with `LinkChat` and `UnlinkChat` for one chat per person. Telegram's own-chat link is the only caller today.
- Chats stay stored apart per network, which the spec chose, so unlinking loses nothing.

## Tasks, each its own commit with tests and mutation checks
1. Store: link two chats to one person, unlink one, merge persons, and move a Request into accepted when linked.
2. Store: a merged message page across the person's chats, ordered by time then ID, with the per-chat cursor that stops a silent gap on any one network.
3. Core and mobile: `linkChats`, `unlinkChat`, merged `messages(personID)`, `markRead` that reads and sends "seen" on every shown chat.
4. Core: unread if any linked chat is; mute per network; an archived Telegram chat drops out of the inbox row but stays in the thread.
5. Core: reply target is a chat of the person, default the one written on last; refuses a chat that is not theirs (anti-goal: wrong network).
6. Core: suggestions by phone number and by name, both dismissible for good, never merging by themselves; networks without numbers give name suggestions only.
7. Core: profile pictures, fetched only when shown, cached, evictable with the media cache.
8. Android: inbox row per person with network badges; unread and mute from task 4.
9. Android: merged thread with a network label on each message and a chip beside the box; chip stays put while a draft exists.
10. Android: "Link to person" in the chat menu, the suggestions list with both pictures and latest messages, unlink, choose name and picture.
11. Android: one notification per person; the reply action names its network, and a half-typed reply keeps its first target.
12. Fake-source tests for the spec's list: linking, both suggestion kinds, reply network and draft rule, notification update during a reply, mute on one network, uneven history.

## Decisions (owner, 2026-12-17: "as you recommend for now"; open to change)
- Suggestions open from an item in the inbox menu, with no badge and no notification.
- A person whose chats are all Requests stays under Requests until one is accepted; linking a Request to an accepted chat accepts it, as the spec says.
- Messenger and Instagram give no phone number: they get name suggestions only; WhatsApp and Telegram also get number suggestions.

## Risks
- Merged paging is the hardest part; the earlier same-millisecond paging bug lives in the same code.
- Whether Android keeps a reply target on an updated notification is unverified; fallback is the first target until dismissal.
- Passing needs a week of daily use with linked people, which can't happen until real logins exist.
