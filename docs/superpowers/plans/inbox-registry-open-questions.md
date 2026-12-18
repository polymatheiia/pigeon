# Inbox snapshot and person registry: decisions and open questions (2026-12-18)

Plan: `2026-12-18-inbox-snapshot-person-registry.md`. Steps 1-5 and 7 are built on `one-thread`. Step 6 (pins and snoozes by person) is built on branch `pins-by-person` (see the last section); it needed `store-export-import` merged first.

## What step 6 will need (written down, nothing done)

Pins and snoozes are stored by chat: `um_pin (network, chat_id)` and `um_snooze (network, chat_id, until_ms, woken, reminded)`, created by `store/10-organise.sql`. Linking two chats already copies the pin and the later snooze to every chat of the person (`Store.shareOrganising`), and deleting a chat drops its rows (`forgetOrganising`). The orphan the plan names is a pin or snooze of a non-Messenger chat that the app stops reporting: nothing deletes it.

1. Migration, number after the latest on the merged tree. `store-export-import` takes `13-backup.sql`, so the next is `14-organise-by-person.sql` (renumber if the merge order differs). It must:
   - add `um_pin_person (person_id PRIMARY KEY REFERENCES um_person ON DELETE CASCADE)` and `um_snooze_person (person_id PRIMARY KEY REFERENCES um_person ON DELETE CASCADE, until_ms, woken, reminded)`, or change the old tables in place;
   - fold the old chat-keyed rows into their person: a person is pinned if any chat of it was; its snooze is the latest `until_ms` of its chats, `woken` and `reminded` taken from that row;
   - drop rows of chats that have no person (a group has none: decide whether a group keeps a chat key; recommended: a group keeps its chat-keyed row, so two key kinds exist, or groups get a person row too);
   - leave `00-latest.sql` equal to the result of all migrations (the store tests compare them).
   - `ON DELETE CASCADE` on the person is what removes the orphan when `UnlinkChat` or a chat's removal deletes the last link.
2. Store (`store/organise.go`): `Pin`, `Snooze`, `Unsnooze`, `Organise`, `WakeDue`, `MarkReminded`, `NextSnoozeMS` take a chat and resolve its person (the chat of a group resolves to itself). `Organise()` must still answer with chat refs for the app (every chat of a pinned person), or the app gets person IDs: see question 1.
3. Registry: `orderRows` (in `core/registry.go`) reads `store.Organise`. With person keys it reads pins and snoozes by `row.PersonID` and no longer loops over members. A group row (`PersonID` 0) needs the chat key.
4. Backup (this is why it waits): in `store-export-import`, `store.Export`/`Import` carry `Pins []ChatRef` and `Snoozes []SnoozeRow` (`store/export.go`, `store/import.go`), and `backup/export.go` turns them into `ppin`/`psnooze` pieces (`backup/run.go` `Pins`, `Snoozes`). Needed:
   - export person-keyed rows as chat refs (a person has chats in the backup anyway: persons are exported through their links), so the backup format and its digests do not change and old backups still restore;
   - import chat-keyed pins and snoozes from an old backup: fold them into the person of the chat after links are restored (links come first in the import order; check it), the same fold as the migration;
   - extend the old-code fixture test (`backup/testdata/oldcode`) with a pinned and a snoozed non-Messenger chat, so an old backup is proved to restore.
5. Android: `EngineApi.pin/snooze/unsnooze/organiseState` keep chat keys (the screens pin a row by pinning each member: `ChatListActivity` `row.members.forEach`). With person keys the call can be one person (`pinPerson(personID)`) but a group row still needs a chat call. Keep the chat calls and resolve in Go: no Android change is then needed and `OrganiseState.apply` stays. `FakeEngineApi` pins/snoozes stay by chat key; add a fake of the person fold only if a test needs it.
6. Tests to write first: a deleted non-Messenger chat (its last link removed) leaves no pin or snooze row; linking two pinned persons keeps one pin; splitting a chat copies the person's pin to the new person (decide: yes, as `SplitChat` does for snoozes today? check `store/link.go`); migration fold test on a database made by `12-indexes`; old-backup restore test.

## Questions for the owner

1. Does the app get person IDs for pins and snoozes, or does Go keep taking chat refs and resolve the person itself? Recommended: chat refs in, person inside (smaller change, same Android code).
2. Groups: a pin or snooze on a group has no person. Recommended: groups keep the chat key (two key kinds in Go, one call for the app).
3. Splitting a chat from a pinned person: does the split chat stay pinned? Today it keeps its own row. With person keys it would have to be chosen. Recommended: the split chat starts unpinned and unsnoozed.

## Decisions made while building steps 1-5 and 7

1. Step 1 pins today's behaviour with a test of three outside networks (`core/registry_test.go`, `TestThreeNetworks*`) through the old `People(external)` entry points, before the registry exists: "from the registry alone" could only be tested after step 2, which has its own registry-only tests (`registryOnly`).
2. The registry is `core.Registry` (`core/registry.go`), built on the store, with Messenger's chats given by a function (`Engine.localMembers`). `Engine.Registry()` exposes it. Networks tell it with `NetworkChanged(network, chats)`: it replaces what it knew of that network and links each one-to-one chat it did not know. It keeps a process-wide set of the chats it linked, so a chat the owner unlinked is not linked back by the next call (the old `Engine.linked` set did this in Kotlin and is deleted).
3. `rows()` in Kotlin does not link. It still tells the registry when the snapshot of a network is read (that is a cache fill, not a link write); `Inbox.sent` still calls `rows`, now served from the snapshot, so it costs no network call.
4. The snapshot lives in `Engine.snapshot` (one per process), passed into every `Inbox` that `Engine.inbox` builds; an `Inbox` made by hand has `Snapshot.NONE` (no caching), so tests that build one see no change. Events drop a network's copy in `Engine.emit`, before the notifier or any screen is told. The "full refresh" is lazy: a copy older than 60 s is read again on the next ask (not a timer). A read that overlaps an event is not kept (version check). A failed read is not kept and tells the registry that the network has no chats, as the old per-call list did.
5. Pacing: one event costs the network that sent it one `chats()` call and every other network none (before: two for each outside network, one for Messenger). Pinned by `NotifierPacingTest`; `NotificationTest.silentAndStatusEventsReadNothingUnlessShown` still holds Messenger at one read per event. A dropped event costs at most one extra read per network per 60 s while the app is asked for chats. `chats()` of the networks is local state (the store, TDLib's model), not a request to the network, so the 60 s refresh adds no network traffic; if a source's `chats()` ever calls out, lengthen `Snapshot.REFRESH_MS`.
6. Test fakes were made to say what the real ones say: `FakeSource.markRead/acceptRequest/deleteRequest` and `FakeEngineApi.acceptRequest/deleteRequest/linkChats` now emit an event, as Telegram's updates and the Go engine do. Without it the snapshot, which trusts events, showed the old state (two tests failed until then). This is the main risk of the snapshot: a real source that changes its chats without an event shows the change only at the next refresh. The three real sources were read for this (Telegram emits `read` and `chat`; the Go engine emits `chat` on accept/delete and `read` on markRead); WhatsApp and Instagram go through the Go engine. Not proven on a phone.
7. Row order moved to Go (`orderRows`): woken first, then pinned, then newest, a woken row counting from its due time if later. The Kotlin row sort is deleted; Kotlin keeps a plain newest-first sort only for the fallback when the engine cannot say who the people are, and the flat `Inbox.chats()` sort (a list of chats, used by the share screen).
8. `Engine.onScreenPerson` is left as it was: a set of chats the thread screen sets from the row it shows. It could be derived from the registry by person ID (so a new chat of the person is covered at once), but that is a behaviour change the plan does not ask for.
9. Old Go entry points are gone: `Engine.People/Suggestions/ReplyTargets(external)`, `mobile.People(external)` etc. The Go engine's `LinkChat` remains for Telegram's new-chat path (`Networks.kt`), which links a chat it just made before any list tells of it.
10. `EngineApi.people/suggestions/replyTargets` lost their `external` argument; `networkChanged` was added (default no-op in the interface).

## Not tested

- On a phone or the real networks: the snapshot trusts events; a source that changes chats without one is only caught by the 60 s refresh.
- A race of `NetworkChanged` calls for one network from two threads: the registry takes a mutex per call, the Snapshot holds a per-network lock around read-and-tell, but there is no stress test.
- Rotation and process restart: the registry starts empty; the first read of each network tells it. No test kills the Go session while Kotlin keeps its snapshot (`Engine.reset` clears both).
- The 60 s refresh with a real clock: tested with an injected clock only.

## Owner answers (2026-12-18)
1. The app's pins and snoozes are keyed by person ID.
2. Groups: the owner had no opinion; default chosen: a group chat (no person) keeps its chat key.
3. A chat split off a person stays pinned if it was pinned.

## Step 6 built: pins and snoozes by person (branch `pins-by-person`)

Owner answer 1 says "keyed by person ID"; that is how the store keeps them. The app is not given person IDs: Go still takes chat refs and finds the person itself (the recommendation of question 1, and the brief for this step), so `EngineApi`, `OrganiseState` and every Android call are unchanged.

Decisions:
1. Two new tables, `um_pin_person` and `um_snooze_person` (`person_id` PRIMARY KEY, `ON DELETE CASCADE` on `um_person`). `um_pin` and `um_snooze` stay, for a chat with no person: a group (answer 2), or a chat nobody linked. A chat has rows of one kind only.
2. Migration `14-organise-by-person.sql` folds the old rows: a person is pinned if any chat of it was; its snooze is the one with the latest `until_ms`, `woken` and `reminded` taken from that row (ties: woken first, then reminded). Folded chat rows are deleted. `00-latest.sql` is v14 and a test compares its schema with a v13 database upgraded.
3. Linking a chat folds its own rows into the new person (`newPerson`, used by `LinkChat`, Messenger's `syncPerson` and the backup import). Merging two persons keeps one pin and the later snooze with its state (before, the merge reset `woken` and `reminded` of the later snooze: that was a side effect of calling `Snooze`, not a choice; it is now kept as it was).
4. Answer 3: `SplitChat` gives the new person a copy of the pin and snooze of the old one (as snoozes were copied before). The same rule for a chat taken off a person that has other chats (`UnlinkChat`), and for a chat that becomes a group (`LinkChat(isGroup)`, Messenger's `syncPerson`): it keeps the person's pin and snooze as chat rows.
5. `UnlinkChat` of a person's last chat drops the person and, by cascade, its pin and snooze: that is the "deleted non-Messenger chat leaves no orphan" case. Deleting a Messenger chat does the same through `unlinkPerson`. A person with other chats keeps its pin.
6. `Store.Organise()` still answers per chat (every chat of a pinned person), so the app and `OrganiseState.apply` are unchanged. `Store.OrganiseByPerson()` answers as kept, and `orderRows` reads it: a row with a `PersonID` by person, a row without by its chat key.
7. Backup: the format and digests do not change. `ExportApp` writes a pin or snooze for every chat of the person (`pinsAndSnoozesByChat`), exactly what the build before wrote; `TestDigestsDoNotChange` pins this. Import (`importOrganising`) runs after the links and folds chat rows into the person (the latest snooze of a person's chats wins, as in the migration); a person that already has a pin or snooze keeps it; a chat with no person gets a chat row. The `oldcode` fixture was regenerated with the build before this change and now holds a pinned and snoozed telegram chat with a person of its own (`tg8`) and one with none (`tg7`), besides the `c1`/`tg9` person.
8. `WakeDue` returns, for a woken person, their first chat in network order (before: the first of the chats that had a row, which was the same chat).

Not done or not solved:
- A chat with no person that the app stops reporting (a group, or an unlinked chat) keeps its chat row: nothing deletes it. Only a person's rows are cleaned. Groups are few and a row is two strings; a clean-up needs the registry to say which chats are gone, which is its own change.
- Android was not changed, so no Android code reads person IDs. If the app should one day pin by person ID, `pinPerson(personID)` is a small addition on top of `Store.Pin`.
- `Store.Organise()` expands a person into a row per chat, including chats the app does not show (archived, requests): same as before.
