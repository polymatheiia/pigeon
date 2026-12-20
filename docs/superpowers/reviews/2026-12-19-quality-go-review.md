# Go engine review, branch `quality` (head 3c3195c)

Read-only review of `engine/`. Lenses: code-review (bugs, concurrency), security-review (input, crypto, data exposure), simplify and deslop (reuse, simplicity, slop), codebase-design (depth, seams), plus account safety (Meta pacing). No code was edited, so the simplify and deslop skills only guided what to look for.

Checks run: `go vet ./...` clean. `go test -race -count=1 ./...` all packages pass (backup, core, fakeig, fakewa, instagram, localmatrix, mobile, store, whatsapp). Nothing was run against a network.
Method: the three earlier reviews were re-checked against the current code and the `go-fixes` commits. The engine files that carry pacing, halting, backup/restore, scheduling and the mobile boundary were then read in full, and the rest was sampled (localmatrix, store, core/newchat, core/history, core/login).
Scope note: `git diff 9a66dc7..HEAD -- engine` is 38 files, +977/-128. Most findings below are about code added by the go-fixes batch.

Result: 0 critical, 3 important, 8 minor, 6 nit.

---

## 1. Status of earlier findings

### final-go-review (2026-12-19), items 1-29 and A-C

| # | Topic | Now | Evidence |
|---|---|---|---|
| A | MarkRead sent a receipt every time | FIXED, with a new gap (see I1) | engine.go:545-583, `NewestIncomingID` (store.go:212), `receipted` map |
| B | RunDue judged the batch by one `now`, held the lock through gaps | FIXED | scheduled.go:133-165 (`sendDue` per message, lock not held across the gap) |
| C | No pacing on sends | FIXED, with side effects (see I3, M6) | `takeSend`, 30 a minute, engine.go:379-391 |
| 1 | Restore re-arms scheduled messages | FIXED | store/import.go:72-76: `scheduled` becomes `late`, "restored: check before sending", not notified |
| 2 | Tombstones cleared by count, overlapping runs | FIXED by serialisation | `BackupExclusive` (core/backup.go:20), used by all four Backup* calls in mobile/backup.go. The count-based clear is correct only while runs are serial; the owner was told (open-questions: add an AUTOINCREMENT migration if two processes ever share a store) |
| 3 | Lost index leaves pieces untracked | FIXED | run.go `indexDamaged` makes every piece dirty |
| 4 | Whole history in memory | FIXED to one chat-month | `ExportMonths` / `ExportMonth`; one month plus its prior piece is still held at once (fine) |
| 5 | Halt write failure only logged | FIXED differently | `haltUnwritten`, retried in `bridge()`. See M7 for a side effect |
| 6 | Eviction deletes sent/restored files | FIXED | store.go:651 `!f.refetch`. See M5 |
| 7 | Search is a full scan | OPEN, skipped by decision | store/search.go:50-60 (`LIKE '% term%'` over two tables, no index). Measure on 200k messages before FTS5 |
| 8 | Picture fetches not paced | FIXED | picture.go token bucket (burst 5, one per 3 s). See M2 |
| 9 | Pending delete can remove a re-used file | FIXED | run.go `live` set subtracted from `drop` |
| 10 | `reserveSlot` race | FIXED | `slotsMu` (connects.go:55) |
| 11 | Login connect dropped when window full | FIXED | `recordConnect` (force) in pairing.go:80. The `force` branch keeps the last `limit` entries, which is correct for a sliding window |
| 12 | Pin/Snooze person lookup outside txn | FIXED | organise.go `pinTxn`/`snoozeTxn`/`unsnoozeTxn` |
| 13 | Two fold functions | FIXED | suggest.go uses `store.Fold` |
| 14 | UnlinkChat undone at restart | OPEN by decision, documented | registry.go comment. Needs a table; owner to say |
| 15 | `um_scheduled.reply_to` dead | OPEN by decision | column, struct field and backup field remain (needs a backup-format change) |
| 16 | Restore path from unvalidated hash | FIXED | restore.go:269 checks 64 lowercase hex |
| 17 | Index-less restore reads whole file | FIXED | `getBytesUpTo(..., maxScanSize)` |
| 18 | KDF params unbounded | PARTLY: ceilings added, no floor (see M1, a panic) | crypto.go:167-173 |
| 19 | Folder merge asymmetry | FIXED by pinning the rule in tests both ways round | decision recorded |
| 20 | MarkRead loads a page of 50 | FIXED | `NewestIncomingID` query |
| 21 | Log scrub is a deny-list | PARTLY: list extended, still a top-level deny-list (see M5) | logging.go:17 |
| 22 | Test gaps | MOSTLY CLOSED by commit titles (receipts, picture pace, halt retry, overlap); not each re-verified | |
| 23-29 nits | `cmp.Compare` FIXED. `Store.MarkEdited` still test-only. Mixed clocks still open (N2) | | |

### 2026-12-18-go-review
Every item of that first review is carried in the table above (the second review renumbered the same list). Nothing from it is open except 7, 14, 15 and the nits.

### 2026-12-19-thermo-review (Go-relevant parts only; the rest is Android)
- 4.2 typed error codes across gomobile: DONE for the two limiter errors (`um:send-rate`, `um:picture-rate`, core/engine.go:366-374, mobile.go:25-29). Other errors still cross as free text: `BackupWrongPassphrase` and the other mobile/backup.go constants, plus `GroupMaybeCreated`, are matched by start of message. That is consistent with the codes' purpose (one parse point), but it is two conventions.
- 3.3 backup scope belongs to the account: DONE (`RestoreWithKey`, mobile/backup.go:84-94).
- 2.3 fake/real drift: partly closed (`mobile/contract_test.go`, folders and backup). Messages, cursors, scheduling and search are on the real Session; clock-dependent scenarios are still not in the contract.
- 4.1, 1.x, 2.1, 2.2, 3.1, 3.2, 5.x: Android-only, not assessed here.

### Items skipped in `docs/superpowers/plans/final-go-fixes-open-questions.md`
All still skipped as stated there; my view in brackets.
1. Item 7, search full scan (performance only; leave until measured).
2. Item 15, drop `um_scheduled.reply_to` (leave until the next schema change).
3. `Store.MarkEdited` (nit; test-only helper, delete with a test rewrite).
4. Mixed clocks `time.Now()` vs `e.now()` (nit N2 below; worth doing, it makes pacing untestable).
5. Review-fixes Q Go#1, pictures of people the network already named (needs a media-download design).
6. Item 4 reactions still read per month (not measured; fine).
7. Item C: read receipts not paced through a slot helper, deduped instead (see I1 and I2; the dedupe has gaps).
8. Item 12: transaction wrap has no reproducing test (guard only).
Decisions taken, not skipped: ClearTombstones kept count-based behind a mutex; halt write failure keeps `haltInMemory` false; send valve 30 a minute; picture limiter 5 then 1 per 3 s; log scrub still a deny-list.

---

## IMPORTANT

### I1. A read receipt can be lost for good, and is not checked against the current bridge
- Where: core/engine.go:545-583 (`MarkRead`), especially :555 and :559, :574.
- Scenario: `SetUnread(false)` runs first (:547), then `e.portal()` runs (:555). While the engine is still connecting, halted or waiting for a connect slot (which can be up to an hour, `ConnectWindow`), `portal()` returns `ErrStarting` or `ErrHalted` and `MarkRead` returns that error. The chat is already read locally. On the next open `changed` is false, so `if !changed { return nil }` (:559) skips the receipt for good: the sender never sees "read". The most common trigger is opening a chat from a notification right after launch. Separately, `receipted[chatID] = newest` is set (:574) before the event is queued, and unlike `queue()` there is no `br != portal.Bridge` check, so a receipt queued to a stopped bridge is also recorded as sent.
- Fix: decide on `NewestIncomingID != receipted[chatID]` (and chat not a request) and drop the dependence on `changed`; call `SetUnread` for the local state but not as the gate. Set `receipted` only after the queue call, and re-check the bridge as `queue()` does. Receipt traffic stays bounded: one per newest incoming message per process.
- Test first: engine in `ErrStarting`, `MarkRead` returns the error, then connected; second `MarkRead` must send exactly one receipt.

### I2. Every outgoing event also sends an implicit read receipt that `MarkRead`'s pacing and dedupe do not see
- Where: bridgev2 `portal.go:899-913` (`ImplicitReadReceipts` path, up to the event's `Timestamp`); all four connectors set `ImplicitReadReceipts: true` (mautrix-meta `connector/capabilities.go:39` and `igconnector/capabilities.go:37`, mautrix-whatsapp `capabilities.go`, fakenet.go:532). Engine side: `queue()` (engine.go:513-535, `Timestamp: m.TimestampMS`), `actionEvent` (actions.go:151-162, `Timestamp: time.Now()`), and so `RunDue` sends.
- Scenario: a scheduled message fires into a chat holding incoming messages the owner never opened, or the owner reacts or edits from a notification. The bridge tells the network "read up to now", while the app still shows the chat unread. The sender sees "read" for something unseen, and the deliberate "once per message, only when unread" rule of `MarkRead` is bypassed by a second, unpaced path. `queueRequestEvent` (inbox.go:131-134) already knows this: its comment says it sends no `Timestamp` for exactly this reason, so the author knew the mechanism and did not apply it to sends.
- Fix: verify first with the fake network that a scheduled send emits a receipt. If it does, give scheduled sends (and ideally every send) an event `Timestamp` that cannot read past the newest message the owner has seen, or set the `Implicit` skip through a capability the engine controls. Where only the owner's own action can send (reply from a chat they are looking at) the current behaviour is arguably right; the unseen-chat case is `RunDue`. Count implicit receipts in the same `receipted` bookkeeping or accept and document them.
- Test first: scheduled message into a chat with an unread incoming message; assert no read receipt to the fake network and the chat still unread.

### I3. The new send valve can turn a scheduled message into `failed` although nothing was sent
- Where: core/scheduled.go:228-245 (`deliver`), with `takeSend` in engine.go:379-391 reached through `Send` (engine.go:402).
- Scenario: `RunDue` sends up to 20 a minute, the owner types and replies at the same time, and the shared limit of 30 a minute is reached. `Send` returns `ErrSendRate`. `deliver` has already claimed the row, then falls into `default:` and stores state `failed` with the text "sending too fast". The owner must find the notice and resend by hand; the message would have gone out a few seconds later. The same applies to `ErrUnknownChat` and other pre-send refusals, which are final, but `ErrSendRate` is transient.
- Fix: treat `ErrSendRate` like `ErrHalted`/`ErrStarting` in `deliver` (back to `scheduled`, or `late` only past the hour) so the next `RunDue` retries; do not count it as an error in `RunDue`'s result.
- Test first: 30 sends in a minute, then a due scheduled message; assert it stays `scheduled` and is sent at the next run after the window moves.

---

## MINOR

### M1. A backup header with `"time":0` panics the process
- Where: backup/crypto.go:167-173 (`parseHeader`); `argon2.IDKey` panics for rounds < 1 (`argon2.go:107`, "number of rounds too small").
- Scenario: a damaged or hostile `um-backup.header` in the chosen folder (SAF folder, possibly cloud-synced) with `"time":0` reaches `derive` in `OpenHeader` from `Setup`, `Restore` or any `Run`. The ceiling check added in 945f2c0 has no floor, so the gomobile call panics and the app process dies, instead of returning `ErrWrongPassphrase`. Needs a header that parses and passes `Version`, `Salt`, `Lanes`; no key is needed, so it works before authentication. (`MemoryKiB` 0 is corrected inside argon2, `Lanes` 0 is already rejected.)
- Fix: add `h.Time == 0` to the rejection; also reject `len(h.Salt) < 8`, which argon2 accepts but is not a header this code wrote. Test: header JSON with `time:0` returns `ErrWrongPassphrase`.

### M2. A picture asked for while the engine is not ready is remembered as a failure for 10 minutes
- Where: core/picture.go:63-72 (`fetchPicture` -> `portal()` error -> `pictures.fail`).
- Scenario: the app asks for pictures of visible rows during `ErrStarting` (waiting for a connect slot can last up to the whole window), when halted, or on a chat that is gone. The error is not `errNoInfo`, so `fail()` records the chat for `pictureRetry` (10 min) and a rate token was already spent. After the engine is up the rows show no picture for 10 minutes. Not an account risk; a user-visible stall.
- Fix: return `ErrStarting`/`ErrHalted`/`ErrUnknownChat` before `take()` and before `fail()`; only network errors from `GetUserInfo`/`Avatar.Get` are failures.

### M3. `Reply` stores the message in two steps and leaves a ghost `pending` message if the second fails
- Where: core/actions.go:225-231 (`UpsertMessage`, then `SetReplyTo`, then `queue`).
- Scenario: `SetReplyTo` fails (database busy past its timeout). The function returns an error, but a `pending` outgoing message is already stored and never queued. The UI shows it, and after a restart it is settled to `unknown`, which reads as "may have been sent". The token from `takeSend` is also spent.
- Fix: put the reply link into the stored message in the same `UpsertMessage` (`m.ReplyTo` is already set), or do both in one transaction; mark the message `failed` on the error path as `notSent` does.

### M4. Network-touching calls outside the valve: React, Unreact, Edit, Unsend, Search
- Where: core/actions.go:164-205 (React/Unreact), :236 (Edit), :261 (Unsend), core/newchat.go:60 (`SearchUsers`).
- Scenario: the 30 a minute valve only counts `Send`, `Reply`, `Retry` and `SendFile`. A UI loop (or a stuck retry on the Kotlin side) can fire reactions, edits or user searches without bound; user search is the one Meta request that has no limiter at all (number lookups are paced, `SearchUsers` is not). Today the app calls search from a button (NewChatActivity.kt:369) so this is not hit, but the engine contract does not prevent it.
- Fix: one `e.paced(kind)` helper: share the minute window for writes (reactions at a looser cap) and give `Search` the `reserveSlot` pattern (e.g. 10 an hour, gap 2 s).

### M5. Cache limit is unenforceable once sent or restored files dominate
- Where: store/store.go:651 (`!f.refetch` skip), 623-660.
- Scenario: the owner sends many photos or restores a large backup; those files have no network `ref`, so `EvictMedia` skips them forever and `total <= limit` can never be reached. Disk use grows without bound by design (the cache holds the only copy). The choice is right for data safety, but it silently voids the 1 GiB `maxCacheBytes`, and a restore can refill the phone with the whole backup's media.
- Fix: either say so in the setting's text, or once a file is in a backup (digest in `um_backup_state`) mark it `refetch`-able through `RestoreWithKey` so it can be evicted and restored again. At least log when the cache is over the limit and nothing can be evicted.

### M6. Valve tokens are spent before the send is known to be viable
- Where: engine.go:402 (`Send`), :450 (`Retry`, before `ReplaceFailed` can lose the race), actions.go:220 (`Reply`, before `UpsertMessage`), media_send.go:53 (`SendFile`, before `copyFile`).
- Scenario: a file that is over the limit or unreadable, a failed store write, or a lost Retry race still uses one of the 30 tokens. Thirty such failures in a minute block legitimate sends with "sending too fast". Low probability; surprising when it happens.
- Fix: take the token immediately before the queue call (after local validation), or give it back on those error paths (`e.sends = e.sends[:len-1]`).

### M7. `bridge()` does a synchronous fsync under `e.mu` while a halt record is unwritten
- Where: core/halt.go:50-56.
- Scenario: the data directory is full or read-only after a halt. Every call to `bridge()` (every `Send`, `MarkRead`, `LoadOlder`, `connected()`, picture fetch) retries `writeHalt` with two fsyncs while holding `e.mu`, which `Halted()`, `WaitingUntil()` and `Started()` also need. The UI polls those, so the UI call path blocks on disk. Short-lived (the halt is already in memory) but easy to avoid.
- Fix: retry at most once per N seconds (store `lastWriteTry`), or on a separate goroutine with a single-flight flag.

### M8. The log scrubber only strips top-level keys, and the account-halt scan sees the raw error text
- Where: core/logging.go:17-39 (`dropPayloads`), :52-60 (`Write`), halt.go:`haltIfAccountLog` (substring match).
- Scenario 1 (data exposure): a line such as `{"req":{"body":"..."}}` or `{"event":{"content":{"body":...}}}` triggers the fast-path check (`"body":` appears) but `delete(line, name)` removes only top-level keys, so nested message text stays in engine.log (1 MiB x 2 files on disk, readable by the app only). The `error` key is also never scrubbed, and library errors sometimes echo the offending payload.
- Scenario 2: `onError(line.Error)` runs on the unscrubbed line and halts on any `error` text that contains an account-error sentence (`ErrCheckpointRequired` etc.). A message whose text is echoed inside an error field (parse failures) could halt the engine until the owner resumes; speculative, needs a library that echoes bodies into `error`.
- Fix: walk nested objects when deleting, and cap `error` length; or switch to the allow-list the previous review suggested (time, level, message, error with payload text redacted, ids, counts). Match account errors only on `errors.Is`-style codes where the library gives them.

---

## NIT

- N1. `core/halt.go:186` / `newBridge` sets `e.mx` before `clearHalt` can fail (`restart`): a failed restart leaves `e.mx` on the unused bridge's connector. Harmless while halted, because every acting path refuses first, but the order is fragile; set `e.mx` inside `clearHalt` with `e.br`.
- N2. Mixed clocks remain: `time.Now()` at engine.go:496 (`outgoing`), :580 (receipt timestamp), halt.go:283 (`reserveConnect`), connects.go:155, pairing.go:80, history.go:61, actions.go:157, media.go:139/163/349, inbox.go:160, scheduled.go:148. Every pacing rule except the send valve and pairing/lookup is untestable with `Config.Now`. One `e.now()` everywhere (including `sleepUntil` callers) is a mechanical change.
- N3. `writeDurably` (connects.go:109-120) truncates in place. A crash between `O_TRUNC` and the write leaves an empty `connects` or `halted` file: `readSlots` then reads it as unreadable and treats the window as full (safe, but the engine will not connect for up to an hour), and an empty `halted` reads as "unknown" halt. Write to `name+".tmp"`, fsync, rename, fsync the dir.
- N4. `errors.Unwrap(err)` as a way to hide the path (picture.go:231-241, media.go, media_send.go:144-147) yields `%!w(<nil>)` if the error is not a `*PathError`. Use `errors.As` with `*fs.PathError` as `copyFile` already does at media_send.go:171.
- N5. Backup `run` ignores `ctx` between pieces and `mobile.BackupRun` passes `context.Background()` (mobile/backup.go:47): a WorkManager stop cannot interrupt a large run. Add `ctx.Err()` at the top of the piece loop and let the app pass a cancellable handle.
- N6. Still unused or dead: `Store.MarkEdited` (store/actions.go:114, test-only), `um_scheduled.reply_to`; `RunDue`'s `deliver` has two separate `SetScheduledState` error-join branches that differ only in the target state (scheduled.go:233-243) and could be one helper.

---

## Architecture and design notes (codebase-design lens)

- `core.Engine` is a wide module: the fields grew to about 40 with 9 mutexes (`mu`, `restarting`, `creating`, `sendsMu`, `receiptsMu`, `backupMu`, `numbersMu`, `mediaMu`, `mediaFiles`, plus the scheduler's two and the history slot). Lock order is not written down. The new pacing code is each its own struct field set on `Engine` (sends, receipts, pictures, due). A `pacer` type owning "valve, limiter, slot files, dedupe" with one interface (`Allow(kind) error`, `Receipted(chat, msg) bool`) would make I1, I3, M4 and M6 one place to fix. Deletion test: the three limiters (`takeSend`, `pictureFetcher.take`, `slot`) each reimplement a window/bucket; they would reappear as one module.
- `store.Store` leaks transactions as a protocol: `Pin`, `Snooze` and friends nest `DoTxn` (works because dbutil joins an outer transaction through the context). Fine, but it should be stated on the type because `importOrganising` depends on it.
- The `Folder` interface (backup/folder.go) is a real seam with two adapters (Dir and SAF); `mobile.Session`'s Backup methods are a pass-through shell, correct for gomobile.
- Error codes: two mechanisms (`um:` prefix codes in core, start-of-message strings in mobile/backup.go). One list in `mobile` would keep the Kotlin parser to one table.

## Security summary (no HIGH findings)
Backup crypto (XChaCha20-Poly1305, 16-byte random prefix plus 8-byte counter, AD binds file name and last-chunk flag, HKDF-separated name and content keys, HMAC names) is sound; truncation and reorder are covered by tests. Restore validates hashes before using them as file names; outgoing media is served only for a regular file directly under `MediaDir` (`Lstat`, `filepath.Base`); header-injection characters are stripped from MIME and file names; SQL is parameterised and search terms are folded to letters and digits (no `%` or `_` reach `LIKE`). The only crash input found is M1 (needs a hostile or damaged header). Logging risks are M8. Nothing logs the passphrase or key; passphrase as Go string is documented.

## Test quality
- Good: schema equality, wire-format, crypto framing tests; claim races for scheduling; contract suite on the real Session; `-race` clean over all packages.
- Gaps to add with the fixes above: I1 (receipt after a not-ready first open), I2 (scheduled send into an unread chat), I3 (scheduled message under a full valve), M1 (header `time:0`), M2 (picture while starting), M3 (SetReplyTo failure), M8 (nested payload).
- 14 `time.Sleep` sites remain in Go tests (core 5, mobile 3, whatsapp 3, instagram 2, in 10 files); acceptable, but those in `core/history_test.go` and `mobile/contract_test.go` sit exactly in the clock-dependent area N2 would make deterministic.
