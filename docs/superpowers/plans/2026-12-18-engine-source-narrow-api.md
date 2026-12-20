# Plan: one engine Source adapter, and a narrower EngineApi with fakes held to the same contract (candidates 4 and 6)

Status: approved by the owner 2026-12-18; NOT built. Build last, after candidates 1, 2 and 5.

## Problem
- `Source` has about 35 members. Search, scheduling, `runDue`, notices and `nextDueMS` are defaults that test `this as? EngineBacked`, so the interface knows its own adapters.
- `MessengerSource`, `WhatsApp.kt` and `Instagram.kt` are near-identical pass-throughs to `EngineApi`. They differ in configuration (network id, label, notice, file limit).
- `EngineApi` has about 130 members and is a JSON pass-through to the 69 `mobile.Session` methods.
- Hand-written fakes (`FakeEngineApi` 922 lines, `FakeSource` 470, `FakeTd` 621) re-implement engine behaviour and drift. The Telegram cursor bug was one such drift.

## Decisions (recommended answers, for you to change)
1. One `EngineSource(api, network, label, config)` replaces the three engine adapters. Per-network differences (group notice, file limit, voice format, login) live in a small config class.
2. Optional features become capabilities: `Source.searches`, `Source.schedules`, each a nullable sub-interface (`Searchable`, `Schedulable`). Telegram implements `Schedulable` itself; callers ask, and no default casts `this`.
3. `EngineApi` is split by what callers use: `Chats`, `Messaging`, `Media`, `Organise`, `Backup`, `Login`, each a small interface. Callers take only the part they need. `RealEngineApi` implements all of them.
4. Fakes are not rewritten line for line. A shared contract suite (the same tests) runs against `FakeEngineApi` and the real `Session` on a fake network. A fake that fails the suite is fixed or deleted.
5. Telegram stays its own adapter; it is the second real kind of source, so the seam stays real.
6. No Go `Session` change except removing methods no caller uses (the Go duplicates are already removed by candidate 1).

## Steps (each its own commit, test first)
1. Write the contract suite for messages, paging cursors, mark read, search, scheduling, pins, with one runner per implementation. Run it against the real adapter first; fix what it finds.
2. Run it against `FakeEngineApi` and `FakeSource`; fix drift found (list each in the commit).
3. Add `EngineSource` with config; move Messenger first, then WhatsApp and Instagram; delete the old classes.
4. Add the capability interfaces; remove the `as? EngineBacked` defaults and `schedules` check; update callers.
5. Split `EngineApi` into parts; change callers one screen at a time; remove unused members.
6. `go vet`, `go test -p 1 ./...`, AAR rebuild, full instrumented run once.

## Risks
- This is the widest change in the Android code: touches nearly every screen. Do it in a separate PR, one network per commit.
- The contract suite may find real bugs in the fakes' users (tests that passed because of a drifted fake).
- Worth stopping after step 2 if it shows the fakes are already faithful: steps 3 to 5 would then be optional.
