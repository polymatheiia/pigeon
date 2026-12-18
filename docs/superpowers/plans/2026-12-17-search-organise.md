# Search, pin, snooze, scheduled messages (milestone 4, part 3)

Source: `docs/superpowers/specs/2026-12-13-search-organise-design.md` (approved). Fakes and the emulator only; nothing on the phone, nothing pushed.
Branch `search-organise`, from `one-thread` (merged in: its Go linking and merged-thread code is the base). Open questions go one line each to `search-organise-open-questions.md`.

## Already in the code (nothing here is duplicated)
- `Source.search(query)` / `Session.Search` find **people to start a chat with** on a network. Message search is new and named `searchMessages` / `SearchAll`.
- Store has `um_chat`, `um_message`, `um_media`, `um_person*`; no index, no pin, snooze or schedule.
- Telegram's messages live in TDLib, not in the Go store: its search and scheduling are Kotlin (`TelegramSource`) against `FakeTd`.
- Each network has its own engine and database. Pins and snoozes are kept by chat reference `(network, chatID)` in Messenger's engine store, which already holds Telegram's person links; a row counts as pinned or snoozed when any chat of its person is. Scheduled messages live in the engine of the network they go to.

## Design choices
- Index: columns `folded` on `um_message`, `um_media` (file name) and `um_chat` (name), written in the same statements as the text, so edits and unsends cannot leave stale text. Folding: lower case, NFD without marks, plus `ł ø đ ß æ œ`. Matching: every query term must begin a word. No FTS table: the encrypted database's FTS support is unverified, and a scan of a personal database is fast enough.
- Snooze rows: `snoozed` until the time, then `woken` (the row sorts at the top and reminds once), cleared when the thread is opened or a message is sent.
- Scheduled message states: `scheduled` -> `sending` (claimed by one compare-and-set, so one sender) -> row removed once the engine took it. `late` (stopped, logged out, over an hour late: waits for the owner), `failed` (refused, never retried), `unknown` (process died while `sending`: never sent again).
- Timers: the engine exposes `RunDue(now)` and `NextDueMS`; the app ticks while alive and sets an exact alarm for the next due time.

## Tasks (each one commit; tests first, mutation-checked)
Go engine
1. Store: migration 4, folding, `Search` over chat names, message text, captions and file names, newest first; requests excluded; edit, unsend and failed-send replacement keep the index true; old rows are folded when the store opens.
2. Store: pins and snoozes (set, clear, list, due, wake, acknowledge), person expansion, merge and split keep them.
3. Store: scheduled messages (add, list, edit, move, cancel, claim, settle, late/failed/unknown).
4. Core: `SearchAll`, pin/snooze calls and `Organise` state, due snoozes with a reminder once (also after a restart), a send ends the snooze without a reminder.
5. Core: `RunDue`: on time, under an hour late, over an hour late, stopped or logged-out network, restart, unknown result, double run, linked person; `SendNow`, `Move`, `Edit`, `Cancel`.
6. Mobile: Session methods (JSON), tests; rebuild the AAR.

Android
7. `Source`/`EngineApi` additive methods, models, the engine-backed sources, `FakeSource`/`FakeEngineApi`.
8. `Inbox.search` merging sources newest first with the network on each hit; `Organise` (pinned first, snoozed out of All and Unread, Snoozed and Scheduled filters).
9. Chat list: search box and results; pin and snooze from a long press; the filters.
10. Thread: opens at a found message; long press on Send picks a time; sending ends a snooze.
11. Scheduled screen (edit, move, cancel, send now) and the owner-facing notices (reminder, late message with send now / move / delete).
12. Telegram: search by TDLib (chats and messages, channels and archived included), scheduled messages by TDLib (server side), against `FakeTd`.
13. The app's ticker and exact alarm; reboot restore.
14. Whole-suite run on the emulator, notes.

## Risks
- Telegram JSON names are written from memory (as in the Telegram plan), unverified against the pinned TDLib.
- Whether /e/OS wakes the app on time is unverified.
- Merged-thread Android UI (one-thread tasks 8-12) is not in this branch: search results open the chat's own thread, and pin/snooze act per chat reference.
