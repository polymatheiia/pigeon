# Engine source and narrower API: decisions and open questions (2026-12-18)

Plan: `2026-12-18-engine-source-narrow-api.md`. All six steps built on branch `engine-source`.

## Step 2 verdict: the fakes were NOT faithful

The contract suite found these drifts (each failed before the fix, checked by mutation):
1. `FakeEngineApi` and `FakeSource` ordered messages stamped alike by arrival; the engine orders by time, then ID.
2. `FakeEngineApi.markRead` of an unknown chat did nothing; the engine fails.
3. Search was only scripted hits in both fakes. It now finds chats by name and messages by text from what the fake holds (word starts, case and accents ignored, requests left out, newest first); scripted `searchHits` stay as extras.
4. `schedule` accepted empty text, a past time, an unknown chat and a request chat; `editScheduled` accepted empty text; `moveScheduled` a past time (both fakes).
5. Sending a scheduled message now, or running what is due, put no message in the chat and sent no event (both fakes).
6. `FakeEngineApi` pin, snooze and unsnooze sent no `organise` event.
7. `FakeSource` had no clock, and its `nextDueMS` was only scripted.
One existing test (`SearchOrganiseScreenTest.aMessageResultOpensTheThreadAtThatMessage`) passed only because of drift 3 (every message matched); its filler messages now differ. No bug was found in the real engine: its contract tests passed first time.

## Decisions
1. The real library cannot hold a Messenger chat on a device (it needs a login), so the contract exists twice with the same scenario names and data: `engine/mobile/contract_test.go` (real Session over fakenet) and `EngineContractTest.kt` (`FakeEngineApi`). Only the pin and snooze scenarios also run on the real library on the device (`RealOrganiseContractTest`). `fakenet.DeliverAt` was added to stamp messages alike. The two copies must be changed together; nothing checks that they agree except a person doing it.
2. `SourceContractTest.kt` holds `FakeSource` and `EngineSource` over `FakeEngineApi` to the same scenarios as the app sees them. Telegram is not in it: it orders pages by its own message numbers, and keeps scheduled messages on its server.
3. `FakeSource.messages` still refuses a cursor of another chat (as Telegram does); the engine does not. Kept on purpose: it catches code that sends a cursor of the wrong chat.
4. `EngineSource(api, network, labelOf, config)`; `whatsAppSource(slot, api)`, `instagramSource(api)` and `EngineSource.messenger(api)` are factory functions. `EngineConfigTest` pins each network's difference. `WhatsAppSource`, `InstagramSource`, `MessengerSource` and `EngineBacked` are deleted.
5. `Source.searches` / `Source.schedules` are nullable `Searchable` / `Schedulable`. Telegram implements both; its `runDue`, `scheduledNotices` and `nextDueMS` do nothing (as the old defaults did for it).
6. `EngineApi` is `EngineNetwork` (Login, Chats, Messaging, Media, Scheduling, Backup) + `EngineRegistry` + `EngineFolders`. The plan named six parts; People/pins/snoozes became `EngineRegistry` and Folders their own.
7. Removed: `EngineApi.unlinkChat` (no caller). Not removed: folder members (the unbuilt folder UI needs them; tested by `FolderContract`), `setPersonName`/`setPersonPicture` (UI plan). The Go `Session` is unchanged, so `UnlinkChat` is still exported there.

## Open
- `Screen.load(api: EngineApi, ...)` still gives a screen the whole engine; narrowing it means a generic Screen. Not done.
- Scenarios not in the contract because the engine's clock cannot be moved from a test in `mobile`: a scheduled message over an hour late waits for the owner; a stopped network holds due messages. The fakes do not model either (a halted fake still sends due messages).
- `FakeEngineApi` page size is 2 (the engine's is 50); the contract reads it from the fake.
- Telegram's reaction to the same scenarios is untested by contract.
