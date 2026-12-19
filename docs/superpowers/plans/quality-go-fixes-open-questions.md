# Quality Go fixes: Kotlin-facing changes and open questions

Branch `quality-go` (from `quality` 3c3195c). Review: `docs/superpowers/reviews/2026-12-19-quality-go-review.md`.

## Go API changes that Kotlin can see

1. `Session.BackupCancel()` is new (gomobile, no arguments, no result). It stops the `BackupRun`,
   `BackupRestore` or `BackupRestoreWithKey` that is running, between two pieces, and does nothing when none runs.
   The stopped call returns an error whose text says the context was canceled. Call it from the WorkManager
   stop callback (N5). Nothing breaks if the app does not call it.
2. New error text from `Session.Search`: `core.ErrSearchLimit`, "too many searches: try again later after HH:MM"
   (10 an hour, not two within 2 s; kept in the file `searches` in the data dir). WhatsApp's search is answered from the shared contacts without a request, so `Profile.LocalSearch` leaves it unpaced; Messenger and Instagram are paced. It has no `um:` code, like
   `ErrLookupLimit`. The app should show it as it shows the lookup limit (M4).
3. `um:send-rate` (`ErrSendRate`) is now also returned by `React`, `Unreact`, `Edit` and `Unsend` (60 a minute
   across chats, separate from the 30 a minute for new messages) (M4). The app already parses the code.
4. `ProfilePicture` now returns the engine's own error (`ErrStarting`, `ErrHalted`/`ErrStopped`,
   `ErrUnknownChat`) as it is, not wrapped in `ErrPictureFailed`, when the engine cannot ask the network (M2).
   If Kotlin treats "the picture could not be fetched" as "do not ask again for a while", that no longer
   applies to these cases: ask again when the row is shown again.
5. `MarkRead` no longer returns early for an already-read chat that is stopped: unchanged for a chat read here
   before; but a chat opened while the engine was starting or halted now still gets its receipt at the next
   opening (I1). No signature change.
6. No change to the backup file format, the schema, or any existing exported signature.

## Behaviour changes worth knowing

- A scheduled message refused by the send valve goes back to `scheduled` (no notice) and is sent by the next
  `RunDue` (I3). `SendScheduledNow` still returns `um:send-rate` to the caller.
- A send into a chat with unread incoming messages carries an event time just before the oldest unread one, so
  the bridge's implicit read receipt does not mark them seen (I2). Reactions, edits and unsends keep the real
  time (their time is also stored locally).

## Items not done, and why

- M5 (cache limit unenforceable): only the "at least log" part is done (one warning in engine.log while the media
  cache is over its limit and nothing can be evicted; `Store.CacheOverLimit()`). Marking backed-up files as
  evictable through `RestoreWithKey` changes what a file means after restore and would depend on the backup
  state; owner to decide. The setting's text is Android-side.
- M8 scenario 2 (account-halt scan sees the raw `error` text): not changed. Only the log output is scrubbed
  (nested payload fields, `error` cut at 300 bytes). The scan must see the whole text to find the account
  sentence, and the library gives no error codes through log lines. Needs a decision on a typed source.
- N2 (one clock everywhere): done for media use times and the mute check. Not done for outgoing message times
  (`outgoing`), the receipt time and action events: tests with the fake clock (which starts in 1970) deliver real
  incoming messages, so ordering breaks in about 6 scheduled tests; a fix needs those tests to deliver at fake
  times. Not done for `reserveConnect`/`recordConnect`/`sleepUntil`/the scheduler gap: they pair a record with a
  real timer, so a fake clock would never let the wait end.
- Review items already skipped by earlier decision, left as the report views them (no migration or format change
  would be needed to do them, but the report says to wait): search full scan (item 7), `UnlinkChat` undone at
  restart (14, needs a table), `um_scheduled.reply_to` (15, needs a backup-format change), the two error-code
  conventions (needs a Kotlin parser change), the `pacer` type and `Engine` width (design note, no behaviour).
- Read receipts owed after a restart: the "owed" mark of I1 is in memory. A chat opened while stopped and then a
  process restart before the next opening is not told. Persisting it needs a column.

## Tests

- Flaky before these changes too (seen on 3c3195c): `TestMetaIsSetUpToFetchFiles`,
  `TestNothingIsAskedWhileConnecting` (a 1-in-15 timing failure when run many times).
- N5 has no red test: the run already ended at the next store call after a cancel, so the new check between
  pieces and the test only pin that behaviour.
