# Review fixes (one-thread), strongest to minor

Source: three read-only reviews on 2026-12-18 (Go engine, Android app, strict quality). Numbers in brackets point at those reports: Go#n, And#n, Q#n. Findings are unverified claims until the fixer has read the code: verify each, write a failing test first (mutation-check it), fix, commit one fix per commit. If a claim is wrong, record that and skip it. Do not push. Architecture candidates (one thread module, inbox snapshot, store export/import, one engine Source adapter, person registry, narrower EngineApi) are NOT in this list: they need the owner's design choice.

## Batch 1: bugs that lose data, break screens, or touch accounts
1. Q#1: Go sends `ChatRef` as `network`/`chatID` (`engine/store/link.go:13`); `Models.kt:194,212` and `FakeEngineApi.kt:802,826,872` use `Network`/`ChatID`. Add a test that runs real `mobile.Session.People`/`ReplyTargets` JSON through the Kotlin parsers (or pin the shape in a Go test plus a Kotlin test on the same literal), fix both sides, and stop `Source.kt:277` hiding a parse error as "Messenger is down".
2. And#1: `PersonThread.kt:20,27` gives every chat the same `beforeID`; `TelegramSource.cursor` (`:1058`) throws on another chat's ID. One cursor per chat. Make `FakeSource.messages` reject a foreign cursor so the test sees it.
3. And#2: `ThreadActivity.kt:410` sets `Engine.onScreenPerson` on a load that ends after `onPause`. Set it only while resumed.
4. And#3: rotation during edit/reply loses `editing`, `replyTo`, `target`, `chosen` (`onSaveInstanceState` saves only `camera`) and sends a duplicate. Save them; clear focus extras after use.
5. Go#2: `NextDueMS` returns a past time while a due message waits for the network, so `Organising.kt:139-143` re-arms an exact alarm in a tight loop. Clamp to now plus a back-off.
6. Go#3: `backup/restore.go:233-235` removes files before checking the transaction error. Remove only on success.
7. Go#1: `core/picture.go:109-115` caches "no picture" for 7 days when `GetUserInfo` returns nil. Do not cache nil as "none"; read the ghost's stored avatar if the library keeps one; add a fake mode returning nil for named ghosts. If the fix needs `intent.SetAvatarURL` in `localmatrix/intent.go:200`, record it as an owner decision instead of guessing.
8. Go#5: `RunDue` (`core/scheduled.go:131-149`) sends all due messages back to back. Pace them.

## Batch 2: medium bugs
9. Go#4: restore omits `folded_name` (`restore.go:202`) and `AND NOT unsent` in the preview query (`:222`).
10. And#4: reply from a person notification marks every member chat read (`Receivers.kt:101`); check each member or mark only the target.
11. And#5: reactions use `chat.key`, not the person slot (`Notifier.kt:352-370`, `reviseReactions`).
12. And#6: failed `rows()` makes `removeRead` cancel person notifications (`Notifier.kt:301,427`).
13. And#7: `Inbox.sent` (`Organising.kt:83`) unsnoozes only one chat; the reply path skips `checkReplyTarget`.
14. And#8: a failed "Send now" from a notification disappears (`Organising.kt:270`).
15. And#9: person thread obeys only the primary chat's stop state (`ThreadActivity.kt:391`).
16. And#10, #11: `Pictures.onLoaded` is one global callback; `scheduling` and `shown` need `@Volatile`/main-thread confinement.
17. Q#8 (non-atomic): `Edit` writes `EditMessage` then `MarkEdited` separately (`core/actions.go:259-264`, `localmatrix/intent.go:92`); fold into one write.

## Batch 3: performance
18. Go#6: `core/suggest.go:101-111` is quadratic; fold once, group by map.
19. Go#7: `core/actions.go:84-93` one query per own message per page.
20. Go#9: missing indexes (`reply_to`, `um_reaction.chat_id`), prune `pictureLocks`/`pictureFailed`, use `e.now` in `picture.go` and `actions.go:80`.
21. And#12, #13: about five `chats()` sweeps per event; person rows reload; `atStartChats` forgets between screens (check against the Meta pacing rules before changing request behaviour).

## Batch 4: structure and simplification (behaviour unchanged; tests stay green)
22. Q#3: `Annotate` second query; add `edited`, `unsent`, `reply_to`, `reply_gone` to `scanMessage`; keep `ReplyToID` plain.
23. Q#4: one `e.members(ctx, external)` instead of three copies (`people.go:66-81`, `suggest.go:63-77`, `reply.go:73-104`).
24. Q#7: one `e.local(ref)` predicate for the eight `NetworkMessenger` checks.
25. Q#6: Notifier sealed `Slot`/`Line` types instead of string-encoded reaction ids and a fake "person" network.
26. Q#9: split `TelegramSource.kt` (extract actions and scheduling). And#15 only as far as this and the next item need: do not start the thread-module redesign.
27. Q#10: `pictureFetcher` type; `dueMu` with the scheduler.
28. Q#8 leftovers: dead `replyTo` parameter of `Schedule` (and column, backup handling: ask the owner if it changes the stored schema), `contains` vs `slices.Contains`, one `chatCaps` helper, nil-to-empty once in `mobile`, unused `changed` params, redundant `unsent` guard in `UpsertMessage`.
29. Go#8, And#16: delete `PersonMessages`/`MarkPersonRead` and `store/thread.go` if still unused; `var _ =` placeholders and the 14-parameter `finish` in `backup/run.go`; `Backup.extras`/`restoreExtras`; `chipAfterReply`'s unused parameter; the duplicate sort in `Source.kt:244,290`; stale KDoc; orphaned comment at `ThreadActivity.kt:978`.
30. And#17-19: tests: direct `PersonThread` tests with page-limited fakes; remove `sleep(2000)` in `OneThreadTest` (lines 215, 222) and rerun about 20 times; stop-check tests for Telegram `edit`/`move`/`cancel`/`sendNow`.
31. Q#2 (pins/snoozes keyed per person instead of per chat) changes the store schema and backup format: do not start; ask the owner.

## Rules
Go: `GOTMPDIR=~/.cache/go-tmp TMPDIR=~/.cache/tmp`, `go vet` and `go test -p 1 ./...` after each batch. Android: emulator-5554 only (AVD `um`), never the phone; rebuild the AAR with `engine/build-aar.sh` after Go changes that Kotlin uses; run the touched test classes after each fix and the full suite once at the end of each batch. The 15 s `eventually` deadline in `Support.kt` is an uncommitted change: commit it with batch 1.
