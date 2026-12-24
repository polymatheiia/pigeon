# Milestone 2, step 1: shared inbox, Telegram text, notifications

Date: 2026-12-13. Status: approved by the owner on 2026-12-13, reviewed, review findings folded in.
Builds on `2026-12-13-unified-messenger-design.md`, which still applies where this is silent.
Items marked **(owner)** are the owner's choices, **(agreed)** were proposed and accepted,
**(call)** were decided while writing and are open to change.

## Intent

Make the app usable for daily text messaging on Messenger and Telegram, so that messages
arrive and can be answered without opening either official app. Milestone 2 covers, in
this order **(owner)**:

1. This document: shared inbox, Telegram text, notifications.
2. Photos, video, voice messages and files on both networks; starting a new chat.
3. Telegram extras: channels and news, bots, forum topics, archive, voice transcription.

Steps 2 and 3 get their own design and plan.

## Goals

- One list of people and groups from both networks, newest first, with a network label on
  each row, and All and Unread filters **(agreed)**.
- Read and reply in text on both networks **(agreed)**.
- Telegram login in the app: phone number, code, two-step password.
- A notification with sender and text, with reply from the notification **(agreed)**.
- A chat muted on its network stays silent **(agreed)**.
- The app stays connected, and comes back after a reboot or after Android stops it
  **(agreed)**.
- A data model in which one person can later have several network identities.

## Non-goals

Media (shown as a label such as "Photo"), starting a new chat, linking people, search,
reactions, editing and deleting from this app, channels, bots, archived chats, forum
topics, secret chats, voice transcription.

## Anti-goals

- A reconnect or crash loop that gets the Facebook account flagged.
- A reply that reaches a different chat from the one the notification or screen shows.
- An update that erases the Messenger login on the phone.

## Constraints

- All development and testing is on the emulator with fake data **(agreed)**. Nothing new
  goes on the phone, and no Telegram login happens, until the milestone 1 run passes
  (2026-12-27 at the earliest).
- Never run `connectedDebugAndroidTest` against the phone. Update it with `adb install -r`,
  which keeps the data.
- The Telegram `api_id` and `api_hash` come from the owner and stay out of git. Without
  them the app builds and runs, with Telegram login unavailable. Tests need neither.
- Telegram's API terms: see the main design. The app states that it uses the Telegram API
  and reports online status only while it is on screen.
- The TDLib database is encrypted with a key held like the current database key. No Telegram
  files are downloaded in this step.

## Approaches

| Approach | Trade-off |
|---|---|
| **A. TDLib in Kotlin, beside the Go engine** | TDLib's own Java interface; Messenger code barely changes; one network can be halted without the other. A crash takes both down; two sources to merge, and search later covers both |
| B. TDLib inside the Go engine (cgo) | One place for merging, one interface to the app; much more connecting code and a harder Android build |
| C. `mautrix-telegram` bridge in the engine | Reuses the most code; shaped around Matrix, so several step 3 features would be missing or need separate work |

**Chosen (owner): A.** C was ruled out.

## Design

### Sources

The screens talk to one interface per network, a source: list chats, list and load older
messages, send, mark read, login, state, and change events. Messenger's source wraps the
current `EngineApi`. Telegram's source wraps TDLib. The inbox merges the sources. A chat is
identified by network and chat id together, everywhere, including in notifications.

A fake of the same interface serves the tests and the emulator.

TDLib is built from a pinned commit with its Java interface, for arm64-v8a and x86_64,
using the scripts in TDLib's `example/android`.

### People

The existing encrypted database gets a person table and a table linking a person to
(network, chat). Each one-to-one chat gets its own person automatically. Groups have none.
No screen shows or edits this yet **(call)**.

### What Telegram shows

- People, ordinary groups and Saved Messages.
- A group with forum topics shows as one chat that can be read, not replied to, until
  step 3, so that a reply cannot land in the wrong topic **(call)**.
- Channels, bots and archived chats are hidden.
- Secret chats are turned off in TDLib, so they stay with the official app **(call)**.

### Unread and mute

- Mute comes from the network. Opening a chat marks it read.
- Messenger mute is read from the bridge's own record (`user_portal.muted_until`), which also
  holds chats already synced. `MuteRoom` alone misses later changes. A chat with no record
  counts as not muted **(call)**.
- The app keeps its own unread state: a new incoming message, or one missed while the phone
  was away that Messenger does not say was read elsewhere, marks the chat unread; opening it here, or your own read receipt from another device, clears
  it. Another person's read receipt clears nothing. Chats already stored start as read, and
  marking unread in the official app does not carry over **(call)**.
- Telegram unread and mute come from TDLib.
- A muted Telegram group still notifies for mentions and replies to you, as Telegram does
  **(call)**.

### Message requests

Messages from strangers sit in a separate "Requests" section, outside All and Unread
**(owner)**.

- Opening a request sends no read receipt **(call)**.
- Requests do not notify **(call)**.
- Accept moves the chat to All; a reply is offered only after accepting. A request can be
  deleted **(call)**.
- The Messenger connector marks requests (the "pending" folder) and can accept them. It drops
  the spam folder, so spam stays in the official app. Read from the code, not tried.
- Telegram has no such folder here, so a one-to-one chat is a request when the sender is not
  in the owner's contacts and the owner has never written to them **(owner)**. Chats and bots
  the owner started are not requests; groups are unaffected **(call)**. Accept moves the chat
  to All on this phone.

### Notifications

- One per chat (per person once linking exists), grouped, updated as messages arrive,
  removed when the chat is read here or elsewhere.
- Only new incoming messages notify, including those caught up after a reconnect. Loaded
  history, edits, deletions and your own messages do not. The engine's events must say which
  is which; today they do not **(call)**.
- Each notification's reply target is fixed when it is posted: network and chat, carried in an
  intent data URI unique to that pair, so one notification cannot take over another's target.
- The lock screen follows Android's setting for hiding sensitive content **(call)**.
- A reply that fails says so in the notification. It is never retried on its own.

### Staying connected

- The foreground service restarts after being killed and starts after a reboot. This reverses
  milestone 1's choice not to restart. The app asks to be exempt from battery optimisation.
- Messenger connects at most 3 times an hour from app starts, counted on disk, so a crash
  loop cannot repeat logins. Past that it waits and says why **(call)**.
- A dropped live connection already reconnects by itself, at most every 5 minutes. A full
  page load (first connect, the 20-hour refresh, a sync error) is retried by the library up to
  10 times over about half an hour, then Messenger stops until restarted.
- After that stop there is no automatic retry. A notification says "Messenger stopped, tap to
  reconnect" **(owner)**. Tapping it makes one connect, under the same hourly limit.
- An account warning stops Messenger as it does now, on disk, with no retry.
- Telegram reconnects through TDLib and obeys its wait times. A revoked or logged-out
  session stops Telegram and shows why. It never logs in again by itself.
- Each network shows its own state, and a halt of one leaves the other running. Both run in
  one process, so a crash takes both down **(call)**.

## Testing and passing

- Fake sources on the emulator cover merging, filters, unread, mute, which messages notify,
  notification reply routing, message requests (kept apart, no receipt, accept), restart after kill and reboot, the connect limit and the
  tap-to-reconnect notification.
- Database upgrade test on a database made on the emulator with the fake network. The phone's
  database cannot be copied, so this does not prove the real login survives the update.
- The step passes on the phone after one week in which messages on both networks notify
  with the app closed and after a reboot, muted chats stay silent, and no account warning
  appears **(call)**.

## Left to the builder

Screen details within the approved inbox layout, how TDLib's binaries are built and kept
out of git, the source interface's exact shape, table layout.

## Unverified

- TDLib has not been built or run here.
- Whether /e/OS keeps the service alive overnight.
- Whether TDLib encrypts downloaded files (believed not). This matters from step 2.
