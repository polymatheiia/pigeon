# Final Go engine review (ui-build 9a66dc7)

Read-only. Method: every item of 2026-12-18-go-review.md re-checked against current code; the open-questions files read; core/scheduled, history, engine send/read paths, halt, connects, backup run/restore, mobile Session re-read for new issues. `go vet ./...` clean. `go test -count=1 ./store ./backup ./core ./mobile` all pass (so every open item below is untested, not failing). Nothing was run against a network.
Key fact: `git diff 0499d7a..HEAD -- engine` touches only `fakenet/fakenet.go` and the new `mobile/contract_test.go`. No engine source changed since the first review, so every old item whose code I re-read is unchanged. (The items "fixed" in review-fixes-open-questions.md, picture nil-handling and the like, were already in 0499d7a.)

Result: 0 critical, 8 important (7 old, 1 new), 10 minor, 6 nit.

## Status of the old review

| # | Topic | Status | Evidence now |
|---|---|---|---|
| 1 | Restore re-arms scheduled messages | OPEN | store/import.go:70-79 only maps sending->unknown; scheduled stays scheduled |
| 2 | ClearTombstones by count, runs may overlap | OPEN | store/tombstone.go:47-50; backup/run.go:660; no lock in mobile/backup.go |
| 3 | Lost index leaves skipped pieces untracked | OPEN | backup/run.go:339-342, 436-439, 622-631 |
| 4 | Backup holds all messages in memory | OPEN | backup/run.go:329-335 |
| 5 | Halt record write failure only logged | OPEN | core/halt.go:144-148, 157-159 |
| 6 | Cache eviction deletes ref-less (sent/restored) files | OPEN | store/store.go:603-651 only skips pending/failed |
| 7 | Search is a full scan | OPEN | store/search.go:82-100 (LIKE on concatenation) |
| 8 | Picture fetches not paced | OPEN | core/picture.go:150 GetUserInfo, only per-chat lock + 10 min backoff |
| 9 | Pending delete can remove a re-used file | OPEN | backup/run.go:632 |
| 10 | reserveSlot unsynchronised | OPEN | core/connects.go:36-70, callers connects.go:137, pairing.go:30/80, lookup.go:24 |
| 11 | Login connect discarded when window full | OPEN | core/pairing.go:80 `_, err = reserveConnect` |
| 12 | Pin/Snooze person lookup outside txn | OPEN | store/organise.go:55-80 |
| 13 | Two fold functions | OPEN | core/suggest.go:49 foldName vs store/fold.go:15 |
| 14 | UnlinkChat undone at restart | OPEN (intent unclear) | core/registry.go per-process `linked` |
| 15 | scheduled reply_to dead | PARTLY: `Schedule` lost its parameter; column, struct field, backup field remain by owner decision (review-fixes batch 4, store-export Q4) |
| 16 | Restore path from unvalidated hash | OPEN | backup/restore.go:269 `hash[:32]` |
| 17 | Index-less restore reads whole file | OPEN | backup/restore.go:122-123 |
| 18 | KDF params unbounded before auth | OPEN | backup/crypto.go:160-166 (1 GiB, time 100) |
| 19 | Folder merge exclusion asymmetry | OPEN, undecided | store/folder.go:285-290, 361-367 |
| 20 | MarkRead loads a page of 50 | OPEN | core/engine.go:516-532 |
| 21 | Log scrub is a deny-list | OPEN, still no concrete leak found | core/logging.go:17-39 (payloadFields list) |
| 22 | Test gaps | OPEN; see "tests" below |
| 23-29 nits | OPEN | not re-verified one by one except 25 (backup/run.go:432 `int(a.TS - b.TS)`) and `MarkEdited` (store/actions.go:114, test-only per review-fixes Q17) |

## IMPORTANT

### A. [new] MarkRead sends a read receipt every time, with no check that anything changed
- Where: core/engine.go:516-540 (receipt queued whether or not `SetUnread` changed anything), called from mobile/mobile.go:300 on every chat open.
- Scenario: the owner flips between chats, or the UI calls MarkRead on each resume. Each call re-sends a `read` receipt for the same newest message to Meta/WhatsApp, and also pays the 50-message load plus `annotate` (old #20). A chat already read on the phone and on the network gets a receipt burst. Account-safety (pacing) item, not only perf.
- Also: the receipt goes out even when `changed == false` and the chat has no unread messages.
- Fix: send the receipt only when `SetUnread` returned changed, or when the newest incoming ID differs from a stored "last receipt sent" per chat; use a store query for the newest incoming id (fixes #20); pace receipts through the same slot/gap helper as other calls.
- Test first: open the same chat 5 times; assert one receipt on the fake network. Chat whose newest 60 messages are mine plus one older incoming: assert a receipt.

### 1 (old). Restore re-arms scheduled messages (duplicate or cancelled message sent)
Still as in the old review. store/import.go:70-79 plus RunDue sending anything within `lateAfter` (1 h). Fix: import every `scheduled` row as `late` with detail "restored: check before sending". backup/extras_test.go still pins the unsafe state (asserts restored row is `StateScheduled`).

### 2 (old). Tombstones cleared by count; overlapping runs lose a delete
Unchanged. A WorkManager run and "Back up now" can overlap (Session has no lock; `sync.Mutex` in mobile.go:210 is only the Fetch progress one). Fix: `Tombstones` returns rowids, `ClearTombstones(maxRowid)` deletes `rowid <= max`; one mutex in core.Engine around BackupRun/Restore/Setup.

### 3 (old). Index lost => skipped pieces untracked => later deletes never applied to them
Unchanged (run.go:339-342, 622-631). Deleted private text stays in the backup. Fix: on `indexDamaged` treat every piece as dirty, or fail with a clear error and rebuild the index from a folder scan.

### 4 (old). Whole history in memory during backup
Unchanged (run.go:329-335; `exportReactions` global map). Stream by chat-month (rows are already ordered).

### 5 (old). Failed halt write keeps the halt only in memory
Unchanged. core/halt.go:144-159: `haltInMemory = !record` is false though the file was not written, so a restart reconnects an account Meta just flagged. Fix: set `haltInMemory` true on `writeErr` (so Resume/Reconnect semantics are honest), retry the write on later `bridge()`/start, and refuse to connect in `Open` if the data dir is not writable.

### 6 (old). Eviction deletes the only copy of sent and restored files
Unchanged. Evict only rows with a ref, or exclude restored/sent (ref NULL) files from the LRU.

### 7 (old). Search is a full scan per keystroke
Unchanged (FTS5 or `LIMIT` on a timestamp-bounded subquery; check the ncruces build for FTS5). Not a correctness bug.

### 8 (old). Profile picture fetches not paced
Unchanged and the only network path without a limit. `GetUserInfo` + avatar download per chat on screen; a fast scroll after login or restore is a burst of ~hundreds. Fix: a `reserveSlot`-style limiter (min gap 2-3 s, N per hour) in `fetchPicture`; soft-fail beyond it. Test with fakenet counting GetUserInfo.

## MINOR

### 9 (old). Pending-delete list can delete a piece rewritten this run (run.go:632). Subtract names written or referenced this run from `old.Pending`.
### 10 (old). `reserveSlot` read-modify-write race between WaitLogin and Resume (connects.go:36). Add a package mutex. Real exposure: the connect limit can be exceeded by one.
### 11 (old). pairing.go:80 discards `retry`: a connect the network made itself is not recorded when the window is full (it records nothing, see reserveSlot "records nothing when full"). Add an unconditional record variant.
### 12 (old). Organise writes look the person up outside a transaction (store/organise.go:55-80, 85-125, 262-274); chat-keyed rows can survive a link. Use DoTxn.
### 13 (old). Use `store.Fold` in core/suggest.go (Lukasz/Lukasz). 
### 16 (old). Validate `Media.Hash` as 64 hex before `hash[:32]` and before opening `.part` (backup/restore.go:269-289). Needs the key, so hardening only; a short hash panics the restore.
### 17 (old). Stat before `os.ReadFile` in the index-less scan (restore.go:122).
### 18 (old). Cap header KDF params (e.g. 64 MiB, time <= 6, lanes <= 8) in parseHeader (crypto.go:160-166); today a hostile folder header allocates 1 GiB.

### B. [new] RunDue uses one `now` for the whole batch and holds `due.mu` through every 3 s gap
- Where: core/scheduled.go:127-165. `late` is computed against `now` taken before the loop; after N sends separated by `dueGap` (3 s) the later messages are older than they were judged. With a restore or a long offline period yielding many due messages (see #1) a message judged 59 min late can go out well over an hour late. Also `SendScheduledNow`/`deliver` wait on `due.mu` for the whole batch, so "Send now" stalls (minutes for 50 messages).
- Fix: recompute `e.now()` per message; release the mutex between messages (claim is already atomic) or use a separate gap clock.
- Test first: 30 due messages, fake clock, assert later ones are held if they cross the hour; SendScheduledNow returns within one gap.

### C. [new] Send paths have no pacing of their own
- Where: core/engine.go:360-372 (Send), Retry 391-420, media_send.go. Owner-typed sends are fine, but nothing caps what the app/contract can push: a UI loop or a bug in the Kotlin side can fire unbounded sends. RunDue is the only paced sender. Suggest a coarse safety valve (e.g. > N sends per minute across chats returns an error) next to the other limits. Judgement call; the code is correct for the stated design.

## NIT

- 14 (old). UnlinkChat is transient across restarts; either persist or document.
- 15 (old). `um_scheduled.reply_to` still carried through store, backup piece and import; owner decision pending. Same migration could drop it.
- 19 (old). Folder exclusion merge rule untested/undecided.
- 21 (old). Switch the log scrubber to an allow-list of keys, or at least add "text", "message", "content", "msg"; the deny-list at logging.go:17 is the only barrier before engine.log.
- 25 (old). `int(a.TS - b.TS)` backup/run.go:432: use `cmp.Compare`.
- `Store.MarkEdited` is used only by tests (store/actions.go:114); delete (review-fixes Q17 is still asking).
- Mixed clocks (`time.Now()` in core/connects.go callers, `outgoing`, `historyDone`) vs `e.now()`; one injected clock would make Send/history tests time-controllable.
- Passphrase crosses as a Go `string` (mobile/backup.go) so it cannot be wiped; accepted by design, worth a comment.

## Open-questions files: what still needs the owner (engine side)
- review-fixes Q Go#1: pictures of people the network already named (`SetAvatarURL` no-op in localmatrix/intent.go:200; option 1 needs a schema column and a backup decision). Still undecided; no code change since.
- review-fixes batch 4: drop `um_scheduled.reply_to` column and backup field (a migration and backup format change); `MarkEdited` delete.
- engine-source: the Go contract (`mobile/contract_test.go`) and `EngineContractTest.kt` are two hand-synced copies; clock-dependent scenarios (an hour late, stopped network holds due messages) are not in the contract. Note #B above is exactly the untested area.
- backup-open-questions: "a crash between removing the old piece and renaming the new one loses that piece's old text" (SAF replace) is a known gap; with #3 it compounds (the next run would rewrite from the store merged with nothing). Disappearing/view-once content is still not excluded from the backup (store does not mark it): a privacy decision still open.

## Tests: quality
Good: schema equality tests, compat wire-format test, crypto truncation/reorder tests, scheduled claim races, engine contract on the real Session. Missing (each is the first test for an open item): index deleted between runs (3), Folder.Delete failing once (9), overlapping runs with an interleaved delete (2), failing halt write (5), concurrent reserveSlot (10), restore of a due `scheduled` row producing a send (1; the existing test asserts the unsafe state), 200k-message backup memory (4), receipts per chat open (A), pictures per minute (8).

## Not re-reported (checked again, fine)
Backup crypto framing and AD, parameterised SQL (search terms folded to letters/digits), claim-then-send atomicity, `Open` settling `sending` to `unknown`, `outgoingFile` path rules, history loading (single slot, `historyDelay`, halted check before each request), connect/pairing/lookup limits with durable file writes.
