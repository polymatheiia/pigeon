# One thread module: paging, covering and reading a thread live in one place

Status: design chosen with the recommended answers (owner: "do everything as recommended, I'll correct if needed", 2026-12-18); NOT built. Build after review-fix batches 2 to 4 are merged on `one-thread`, because they edit `ThreadActivity.kt`. Separate PR.

## Problem
`PersonThread` (43 lines) is shallow: its interface is nearly its body, and the rules around it live in `ThreadActivity` (1141 lines):
- "Page back until a time is covered" is written three times: `load` for a found message (focus, ~371), `load` for a reread (~385), and `PersonThread.back` for a merged thread.
- `atStartChats` (which chats the network has no more of), `asked`, and the "ask the networks that hold the thread, one after the other" loop (`loadOlderOfPerson`) are screen fields, so a second screen would copy them.
- `markRead` (~899) decides which chats of a person are unread and marks each; the same rule exists a second time in `Receivers.kt:97-102` (notification reply).
- Go holds an unused copy of the merge: `store.PersonMessages` (`store/thread.go`), `core.PersonMessages`, `core.MarkPersonRead`, and the `mobile.Session` methods. It cannot be used as the real merge, because Telegram chats live in TDLib and not in the Go store.
- The cursor bug (a message ID from one chat given to another) was fixed in `f5db69c` by passing a per-chat cursor, but nothing in the interface prevents it: `Source.messages(chatID, beforeMS, beforeID)` still takes bare strings.

## Decisions
1. Kotlin owns the merge; the Go copy is deleted. Reason: Telegram is Kotlin/TDLib, so only Kotlin sees all chats.
2. One module, `Thread`, replaces `PersonThread`. A single chat is a thread of one chat; the single-chat screen and the person screen use the same code.
3. Interface (all blocking, called off the main thread by `Engine.call`):
   - `Thread(inbox, chats: List<ChatKey>)`, owning `atStart` and the "asked" flag.
   - `newest(): Page`
   - `before(shown: List<Message>): Page`, the next page back with one cursor per chat (`Cursor(timestampMS, id)` is a small class, so an ID cannot be passed without its time and chat).
   - `through(shown: List<Message>, timeMS: Long): List<Message>`, pages back until a time is covered (the one loop that exists three times today; capped by `MAX_FOCUS_PAGES`).
   - `loadOlder(shown): Page`, which asks the networks that hold the thread (what `loadOlderOfPerson` does) and returns the page and `atStartOfAll`.
   - `markRead()`, which marks every unread chat of the thread read.
4. Not in the module: reply target (`Inbox.replyTargets`, `checkReplyTarget`) and `Engine.onScreenPerson`. Reply targets come from Go's person registry and belong with candidates 2 and 5.
5. The equal-timestamp gap found in review of `f5db69c` is fixed here, test first: a chat with nothing shown yet is read from `(beforeMS, "")`, which skips its messages stamped in the same millisecond as the oldest shown message. The cursor for such a chat becomes "at or before `beforeMS`, any ID, excluding messages already shown", or the module asks the source for the page including `beforeMS` and drops what is shown.
6. Tests go through the module with two fake chats on two `FakeSource`s whose message IDs clash (`m1` in both) and whose messages share a millisecond. `PersonThreadTest` is the starting file; the existing `OneThreadTest` cases stay as the behaviour check on the screen.
7. Receivers.kt reply notification uses `Thread.markRead()` for a person, so the rule is written once.

## Left alone
`Source`'s method shapes (candidate 4), `Inbox.rows` and the person registry (candidates 2 and 5), the Go `Session` API apart from the deletion below, search and scheduling.

## Steps (each its own commit; tests first)
1. Test: same-millisecond messages in two chats are not skipped when a page starts from a chat with nothing shown. Fix inside `PersonThread.page` (decision 5).
2. Add `Thread` with `newest`, `before` and `through`; `PersonThread` becomes a thin file or is removed. Move the three covering loops in `ThreadActivity.load` onto `through`. Behaviour tests unchanged.
3. Move `atStartChats`, `asked` and `loadOlderOfPerson` into `Thread.loadOlder`; the screen holds one `Thread`.
4. Move `markRead` and the reply-notification mark into `Thread.markRead`.
5. Delete `store.PersonMessages`, `core.PersonMessages`, `core.MarkPersonRead`, `mobile.Session.PersonMessages`, `mobile.Session.MarkPersonRead`, their tests, and `ThreadPage` if nothing else uses it. Check first with `grep` that no Kotlin `EngineApi` member and no test uses them.
6. `go vet`, `go test -p 1 ./...`, rebuild the AAR, run `PersonThreadTest`, `OneThreadTest`, `ThreadActionsTest`, `RealEngineTest`, then the full instrumented suite once.

## Risks to check while building
- A rotation while a page is loading (the screen keeps one `Thread`; state is rebuilt on recreate, `atStart` is lost): decide whether `atStart` is saved in the instance state or relearned (relearning costs one network request per chat at the top).
- Telegram throws on a foreign message ID; the new tests must include `TelegramSource` or its fake with that behaviour.
- `MAX_FOCUS_PAGES = 400` is a loop cap for a found message; keep it inside `through`.
