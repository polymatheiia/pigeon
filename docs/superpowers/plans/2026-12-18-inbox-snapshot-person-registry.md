# Plan: one inbox snapshot and one person registry (candidates 2 and 5)

Status: approved by the owner 2026-12-18; NOT built. Build only after the one-thread module (candidate 1) lands.

## Problem
- `Inbox` (Source.kt:225) is a loop plus a sort. Each caller (`Notifier`, chat list, thread, organise screens, receivers) reloads every source on every event, so one event costs several sweeps of `chats()`.
- `Inbox.rows()` hides a write: it links chats into people while it builds the list, and keeps a process-wide mutable set.
- Messenger's engine plays two roles: its own network and the person registry. Every call sends all other networks' chats to Go as JSON (`externalJSON`).
- Ordering is written twice (Go `buildRows`, Kotlin `ordered`). Pins and snoozes are keyed by chat in Messenger's store and may be orphaned when a non-Messenger chat goes.

## Decisions (recommended answers, for you to change)
1. Registry lives in Go, as its own object next to the store, not inside the Messenger engine. It owns rows, suggestions, reply targets, ordering and links.
2. Kotlin `Inbox` keeps one snapshot per network. A network's own event invalidates only its snapshot; one `chats()` call per event, shared by screens and `Notifier`.
3. Kotlin tells the registry when a network changed (`networkChanged(network, chats)`), instead of passing all chats on every call. The registry returns rows from what it was last told.
4. Linking happens once, when the registry learns of a chat. `rows()` becomes a pure read.
5. One sort, in the registry. The Kotlin `ordered` copy is deleted.
6. Pins and snoozes move to person keys here (answers open question 1 in `2026-12-18-owner-decisions-recommended.md`): migration `14-organise-by-person` (12 is `12-indexes`, 13 is `13-backup` on `store-export-import`; renumber if that branch lands differently; build 2+5 AFTER `store-export-import` is merged, since its export/import is where the pins/snoozes backup change goes), backup piece updated, old chat-keyed rows folded into their person on migration.

## Steps (each its own commit, test first)
1. Go test with three fake networks: rows, order, links and suggestions come from the registry alone.
2. Extract the registry from `core/people.go`, `link.go`, `reply.go`, `suggest.go`; add `networkChanged`. Keep the old `People(external)` as a wrapper until step 5.
3. Kotlin snapshot in `Inbox`, with a test source that counts `chats()` calls: one event, one call.
4. Move `Notifier`, chat list and thread to the snapshot; remove the per-call `external` argument.
5. Remove the wrapper and the Kotlin sort; make `rows()` free of writes.
6. Pins and snoozes by person: migration, store, backup, Android calls; test that a deleted non-Messenger chat leaves no orphan.
7. `go vet`, `go test -p 1 ./...`, AAR rebuild, full instrumented run once.

## Risks
- Stale snapshot if an event is missed: add a periodic full refresh and a test for a dropped event.
- Migration of pins and snoozes changes the backup format: old backups must still restore.
- Touches `Source.kt`, `EngineApi.kt` and `mobile` that candidates 4 and 6 also change, so do those after.
