# Not-built list and calls decisions (owner, 2026-12-19)

Branch `not-built` from `origin/main`. One change per commit, test first, no push, full instrumented suite twice at the end of each part.

## Part A: the "not built" list
1. Move the strings built in Kotlin code to `strings.xml`: mechanical, in batches of one package per commit, same text, tests unchanged (they match text). Watch concatenation and `format` calls (use format args), plurals, and anything shown from the engine.
2. Split `EngineNetwork` into network and scheduling/backup parts; cut the bodies of `Engine` and `Look` into smaller files by responsibility. No behaviour change; each split its own commit; suite after each.
3. Review the Kotlin-built screens (login steps, backup, scheduled) for one filled primary action per screen; the rest tonal.
4. Skipped review items: Switch/RadioButton selected state not by fill colour alone; chat-list header at most three accent buttons (move the rest into an overflow or tonal row); give the four unnamed fields names (labels or content descriptions).
5. Persist the "owed" read receipt across a restart (column or small table, not in the backup).

## Calls: owner answers
1. Telegram-only in-app calls; WhatsApp, Messenger, Instagram stay on their official apps. (One day: research other solutions.)
2. Media library: DECIDED, skip ntgcalls entirely; start from Telegram's own tgcalls (the call code of the official apps). Trial module on Telegram test servers with tgcalls; no ntgcalls anywhere.
3. Trial on Telegram TEST servers.
4. New permissions allowed: `CAMERA`, full-screen intent, a call foreground service type.
5. Never send any call stanza from WhatsApp or Meta clients, and declining a WhatsApp call from the app (`RejectCall`) is allowed: owner said yes to both (confirmed).
6. Muted, snoozed and Requests chats show a call as missed; Do Not Disturb silences the ring.
7. Call button target: DECIDED, like the dual-SIM prompt: pressing Call asks which network to use, listing the networks the person is on (name and app icon, newest-active first); the choice opens that official app (Telegram: in-app call once built). Optional "remember for this person", off by default. Person on one network: no prompt. App not installed: say so in the list and disable that row.
8. The owner tests the official-app deep links by hand on the M31 (wire them after).
9. The first real Telegram call: whenever everything is ready; owner is not bound by anything.

## Part B: calls (after Part A), per `2026-12-17-calls.md`
Tasks 2 (call entries in threads), 3 (decline-only ring screen for Telegram), 4 (RejectCall, last), 6 (trial module on Telegram test servers with tgcalls; if it cannot be built here, report what is needed), 7 and 8 only if the trial passes. Task 5 (network chooser) can be built now; the deep-link targets are wired after the owner's by-hand link test. Trial uses tgcalls, not ntgcalls.
