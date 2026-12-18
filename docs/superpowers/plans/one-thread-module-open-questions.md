# One thread module: decisions and open questions (2026-12-18)

Decisions made while building (plan: `2026-12-18-one-thread-module.md`):

1. Name: the class is `ChatThread`, not `Thread`. A class called `Thread` in the app's package would hide `java.lang.Thread` for every file in it, and `Thread.sleep` is used in many tests.
2. Inbox is passed to each call (`newest(inbox)`, `before(inbox, shown)`, ...) and not to the constructor: `Engine.inbox(api)` builds a new `Inbox` on every `Engine.call`, and the screen has no `api` outside one.
3. The `asked` flag is returned in `ChatThread.Older.asked`, not kept as module state: it was only a hand-off to the screen. It is true only in a thread of more than one chat; one chat needs no reread after its network answered.
4. The thread of one chat is `ChatThread(listOf(key), stamped = false)`: its messages carry no chat, because the message list shows a network label on every message that has one. A person's thread (even of one chat) is stamped.
5. A chat with nothing shown yet is read with `messages(chat, oldestShownMS + 1, "")` and what is not before the oldest shown message in the thread's own order `(time, id)` is dropped. This needs no message ID of another chat (Telegram throws on one) and skips nothing stamped in the same millisecond. Checked against the Go store (`timestamp_ms < $2`) and `TelegramSource` (`date * 1000 < beforeMS`) by reading them; only the fake was run.
6. Rotation and `atStart`: the screen is recreated on rotation (no `configChanges`), so the `ChatThread` and its `atStart` are rebuilt. Decision: relearn, do not save in the instance state. Reasons: it is what the single-chat screen already did (its `atStart` boolean was never saved); a saved "no more" would hide history for good if a network later backfills; relearning costs one `loadOlder` per chat, only when the owner scrolls to the top again. A load that is running during a rotation is dropped with the old screen and started again by the new one. Not tested on the emulator (no rotation test exists for paging).
7. `through` is capped at 400 pages for all three callers (it was only the found-message loop). A reread that would need more than 400 pages stops there.
8. `markRead(inbox, unread, ifNothingNewSince)`: tries every chat and throws the first failure after the last (the screen used to stop at the first). The "unknown chat counts as unread" rule is `ChatThread.unread(known)`; the reply notification has the opposite default for chats not in its list (it only considers chats it knows are unread), so it passes its own list.

Open questions for the owner:
- Search focus in a person's thread: `loadPerson` still ignores `focusID`; `through` could now open a person's thread at a found message. Not done (not in the plan).
- `ChatThread.atStart` is `internal` only so tests of `before` can set it; the alternative is to test `before` only through `loadOlder`.
- Messages of a chat in a person's thread whose order is by `(time, id)` with IDs of different chats: two chats' messages of one millisecond are ordered by ID string, which is arbitrary but stable. A network-side order would need a per-source sequence number.
