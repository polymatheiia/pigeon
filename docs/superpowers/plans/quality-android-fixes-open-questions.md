# Android quality fixes: open questions and skipped items (2026-12-19)

Source: `docs/superpowers/reviews/2026-12-19-quality-android-review.md`, the MOTION list in HANDOFF.md, UI review sets A/B/C.

## Needs a Go change (not done, engine/ untouched)
- I1 (rest of it): "restore only while the store is empty" is already what Go does when `confirm=false` (`ErrNeedsConfirm`, nothing changed). Android now passes `confirm=false` and pays the debt after one attempt. Still open on the Go side: a restore of an owed scope racing the first sync/link of the same account (both write the store); Go could take the account's store lock for the restore. Also the state event is now sent after every completed restore, whatever it brought.
- m4: backup `runNow` stops waiting after 30 min while the Go call goes on; needs a cancel (context) on `backupRun`.
- m11: `onStopJob` cannot stop the Go call; same cancel.

## Skipped, with reason
- I3 `activeNotifications` on the main thread (7 sites): the reads are the ground truth for notifications the owner swiped away; a cache updated only by our post/cancel goes stale on a swipe and would change when the summary is re-posted and what "read elsewhere" cancels. Needs a decision (cache with a refresh per burst on a worker, accepted staleness) before code. Not started.
- I2, search part: search already runs on `Engine.call` (cached pool), not on `reads`; only the name-lookup wait was fixed.
- I5 remainder: filled-accent-only buttons in `chat_list.xml`, photos reserving no space until decode, avatar slot GONE shift, long-press cue, `strings.xml` empty (0 strings; a large mechanical move of every literal). Needs owner design decisions (primary action, string extraction) or a device look.
- m2 split of `Engine`/`EngineNetwork`, `Look.kt` split: no behaviour change, large; do as its own refactor.
- m3 `MediaRows` pinning a destroyed activity, m5 picture background decode on the UI thread, m6 palette per list row: design changes to caches and callbacks, not started.
- m7 Switch/RadioButton selected state only by fill colour: needs a look on a device.
- m8 remainder: up to eight accent buttons in the chat-list header, four fields without a name, no line height in `type.xml`, window title on every screen.
- n2, n3, n4, n5, n6: not rechecked/fixed (nits needing a device or an owner edit).
- t3 first-test assertion that `CleanSlate` ran, t7 `-e strictCleanSlate`: a `RunListener` cannot fail a test; throwing from it makes the runner drop the listener. Needs a JUnit rule in a shared base class, which every test class would have to adopt.
- t6: 68 -> about 60 sleep sites; the 7+7+6+5+5+4 sleeps of the WhatsApp, Telegram login/auth and inbox tests were not converted, and the sleep-to-barrier changes made here were mutation-checked only where noted in the commits (ThreadMotion, tab scroll, slow lookup, backup run).
- MOTION: items 1-4 are in one commit and 5-6 in another (the code is one block). Reduced motion (animation scale 0) makes the 100 ms cue instantaneous by the platform's own rule; the cue shows when a caller passes `reduced = true` with the scale at 1 (tested that way).
