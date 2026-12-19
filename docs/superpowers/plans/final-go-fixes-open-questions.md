# Final Go fixes: open questions and decisions taken (branch go-fixes)

Decisions taken where no owner answer existed, and the safest option each time.

## Kotlin side (not edited; for the Android agent)
1. New Go error `core.ErrSendRate` ("sending too fast: wait a moment") from `Send`, `Reply`, `Retry` and `SendFile` when more than 30 messages go out in a minute across chats (item C). The Kotlin side should show it as a short notice and keep the draft. No signature changed.
2. `ProfilePicture` can return an error wrapping `ErrPictureFailed` with "asked too fast, try later" when the engine's picture limiter (burst 5, then 1 per 3 s) is empty (item 8). It is not remembered as a failure: ask again when the picture is on screen again. Existing handling of `ErrPictureFailed` is enough.
3. A restored scheduled message now comes back as state `late`, detail "restored: check before sending", not notified, so the owner is told through `ScheduledNotices` (item 1, owner decision 6: held). Kotlin tests that assert `scheduled` after a restore need updating.
4. `MarkRead` sends the network receipt only when the chat had something unread here, and once per newest incoming message per process. No signature change.

## Decisions taken
- Item 2: the report asked for `ClearTombstones(maxRowid)`. SQLite reuses rowids once the table is empty (no AUTOINCREMENT), so a mark is not safe against a late clear without a migration of `um_backup_tomb`. Taken instead: one `Engine.BackupExclusive` mutex around BackupSetup/Run/Restore (the overlap is what lost a delete). The count-based clear stays correct when runs are serial. If the app ever gets two processes on one store, add the AUTOINCREMENT migration (16) then.
- Item 5: a failed halt write keeps `haltInMemory` false (so `Reconnect` still refuses after an account warning, which is the safe side; the report suggested true). It sets `haltUnwritten` and `bridge()` writes the record again on the next use. Not done: refusing to connect in `Open` when the data dir is not writable.
- Item C: limit is 30 sends a minute (a person never types that fast, RunDue sends at most 20 a minute). Judgement call: change `sendsPerMinute` in core/engine.go if wrong.
- Item 8: burst 5, then one per 3 s, by the engine clock; beyond it the call fails softly.
- Item 21: still a deny-list, extended with text, content, msg, caption, preview, snippet. "message" cannot be on it (it is zerolog's own message field). An allow-list would drop fields the bridge's debugging needs; not done.
- Item 14: documented (the unlink memory is per process). Persisting needs a table; owner to say.
- Item 19: the merge rule (in by hand beats out; out on one side and no row on the other is out) is pinned by a test both ways round. No behaviour change.

## Skipped, with reason
- Item 7 (search is a full scan): performance only. FTS5 needs a migration, a virtual table with triggers and a build check of the ncruces SQLite. Measure on a 200k-message store first.
- Item 15 (drop `um_scheduled.reply_to`): recommended answer is to drop it in the migration that follows the next schema change, and this branch needed none. Dropping it changes the backup format; left.
- `Store.MarkEdited` (nit): tests in backup and store still use it as a setup helper; deleting means rewriting them. Left.
- Mixed clocks (`time.Now()` vs `e.now()`) (nit): Send timestamps, history and connects; moving them changes what every Send test sees. Left. RunDue now uses `e.now()` per message.
- Review-fixes Q Go#1 (pictures of people the network already named, recommended option 1 with a `um_mx_profile` column, not in the backup): needs a media-download design for the stored mxc URI; not built.
- Item 4 is done by chat-month reads (`ExportMonths`/`ExportMonth`); reactions are still read per month. Not measured on 200k messages; the test pins that no run holds more than one piece's messages.
- Item C pacing of read receipts through the slot helper: deduped instead (one per message), no extra limiter.
- Item 12: wrapped in transactions; the race could not be reproduced in 3000 iterations before the fix, so the test is a regression guard only.
