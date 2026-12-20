# Calls, Part B: choices made, risks, and what was not built

Branch `calls` (from `not-built`). Not pushed. Plan: `2026-12-17-calls.md`; owner answers: `2026-12-19-not-built-and-calls-decisions.md`.
Nothing was logged in to any account or network; fakes and the emulator only. No call stanza of any kind was written for WhatsApp or Meta.

## Built

- Task 2, call entries: engine migration 19 (`um_call`, a mark on the message: video, missed, incoming, declined, duration). Read from the
  connectors' own `com.beeper.action_message` of type call (WhatsApp's "Incoming call" line, Messenger's `CallLogToMatrix`, both E2EE and
  attachment forms). `call_start_notices` stays true (test `TestCallStartNoticesSurviveTheOverrides`, also after `core.Open`). Telegram:
  `messageCall`, `messageGroupCall`, `messageVideoChatStarted/Ended` in Kotlin (`tgCall`).
- Task 3, ring screen for an incoming Telegram call: `updateCall` (incoming, `callStatePending`) -> `CallRinger` -> notification (category call,
  full-screen intent, insistent default ringtone, Decline action) and `RingActivity` (Decline only). Any later state (answered elsewhere, hung up,
  error) ends the ring. Decline = `discardCall`.
- Task 5, the Call button (see the list of intents below).
- Task 4, WhatsApp decline: whatsmeow `RejectCall` only (the one call node the library sends).

## Choices that may need the owner's eye

1. **A call's mark is not in the backup** (store `leftOutTables`): a restored call is its line of text ("Missed video call"), without the icon and the
   Decline button. The mark would need a backup format change.
2. **WhatsApp never says a call ended.** The connector ignores `CallTerminate`, so the line stays "Incoming voice call" and never becomes "missed".
   Decline is offered for one minute after the line arrived (`callRingMax`); after that the engine says the call is over and sends nothing.
3. **Muted, snoozed, request, archived and unlisted chats do not ring** (`RingPolicy`); they are not declined either: the call ends by itself and
   the thread gets the missed-call entry from TDLib. A non-muted chat also gets the ordinary notification for that entry.
4. **Do Not Disturb**: any interruption filter other than "all" counts as on (priority-only too), so even a call from a starred contact is silent. The
   call still shows as a quiet notification with Decline, no sound, no full screen. The channel does not ask to bypass DND.
5. **Full-screen intent**: `USE_FULL_SCREEN_INTENT` is in the manifest. If Android 14+ has it switched off for the app the system shows a heads-up
   notification instead; there is no settings row yet that sends the owner to the permission page.
6. A ring times out after 60 s (`setTimeoutAfter`). The ring needs the app process: it is up while the foreground service runs.
7. `<queries>` (six official-app packages) added to the manifest: not a permission, but Android 11+ hides other apps without it, and the Call
   list needs "is it installed" and the app icon.
8. "Remember for this person" is kept in its own preferences file (`call_choice`), on this phone only, not in a backup and not an AppSettings key. A
   remembered network whose app is gone is asked about again. It is undone from the thread's More menu ("Ask which network to call on").
9. The Call button is hidden for groups and for message requests; for a person with no network that has an official app it is hidden too.
10. Both WhatsApp accounts count as WhatsApp's app (two rows, same package) because the app cannot tell which number is open.
11. Call words ("Missed video call", "Outgoing voice call, 1:05") are plain Kotlin like the other thread words (`ThreadRows`), not in `strings.xml`.
12. `FakeTd` needed nothing new; `FakeEngineApi.add(call = ...)`, `FakeEngineApi.declined`, `declineFailure` are new test aids. `TestHooks` got
    `CallTargets.installed`.

## UNVERIFIED: official-app intents the owner must try by hand (M31)

Nothing here was run against a real app. Each is pinned as written by `CallButtonTest.theOfficialAppIntentsAreTheGuessesThatWereWritten`.

| Network | Intent | What is guessed |
|---|---|---|
| Telegram | `ACTION_VIEW tg://user?id=<chat id>`, package `org.telegram.messenger` (or `.web`) | the chat id of a private chat is the user's id; opens the profile; whether a call starts is unknown |
| WhatsApp | `ACTION_VIEW https://wa.me/<digits of the chat's phone>`, package `com.whatsapp` (or `.w4b`) | opens the chat, not a call; with no number the app's launcher intent |
| Messenger | launcher intent of `com.facebook.orca` | the app's chat id here is not Messenger's own id, so no link can name the person |
| Instagram | launcher intent of `com.instagram.android` | same |

Package names are from memory; /e/OS may carry a different Telegram build.

## UNVERIFIED: WhatsApp `RejectCall`

- The creator JID is read from the connector's own line ID `fake:<chat>:<creator>:call-<id>` (the creator may be the LID/PN swapped one). Whether
  WhatsApp accepts that JID in `call-creator` is unknown, and whether declining on this linked device stops the phone ringing too.
- It is the first call-related node this app would ever send to WhatsApp. Account risk: low, one node per tap, only for a call that rang in the last
  minute. It was tested against a recorder, never against WhatsApp. Flagged for the owner, as the plan asks.

## Task 6, trial module with Telegram's tgcalls on Telegram test servers: NOT BUILT, stopped at the feasibility check

What is needed, in the order it blocks:

1. **No `api_id` in `android/local.properties`**, and TDLib is not built here (`android/app/tdlib` does not exist; `scripts/build-tdlib.sh` only has a dry
   run). Telegram is not even configured in this build. TDLib's test servers need a valid `api_id` and `api_hash` too (the owner's own, from
   my.telegram.org; this session cannot make one without a phone number). Test accounts themselves need no phone of the owner's (Telegram's documented
   `99966XYYYY` numbers with a code of the DC digit repeated: from memory, not tried).
2. **tgcalls is not a library to fetch, it is in Telegram's Android source** (`DrKLO/Telegram`, GPL-2.0, about 1 GB, pushed 2026-12-08). Its call code
   is `TMessagesProj/jni/tgcalls` plus `jni/voip` (4.8 MB of JNI and CMake), and these are git **submodules** that need the whole of Telegram's WebRTC
   fork (`jni/voip/webrtc`, WebRTC M159, C++20), `td`, `ffmpeg`, `libvpx`, `dav1d`, `xiph/opus*`, and `prebuild/lib/<abi>/libopus.a`. The CMake files
   are Telegram's, tied to its NDK and its generated source lists (`webrtc_sources.cmake`, `webrtc_generated`). Building is a few hours and several GB of
   RAM on an 8-core machine that has 2 GB free memory now; the NDK here is r30 (Telegram's CMake was not tried with it). Gradle is offline; the build
   needs a CMake/NDK path and several downloads (git submodules).
3. **A Kotlin/Java side that does not exist**: Telegram's `org.telegram.messenger.voip.Instance` wrapper (its own classes) or a new JNI binding, to be
   fed `callStateReady` (servers, protocol, encryption key, `custom_parameters`).
4. **Two test accounts and two instances** to call between (emulator plus a second device or emulator), with microphone and camera through the emulator.
5. **Licence**: tgcalls and the Android client are GPL-2.0, not LGPL; fine for an app that is not distributed (the owner's premise), to be reconsidered
   if it ever is.

Tasks 7 and 8 (media, group calls) were therefore not done. Nothing in this branch depends on them: the ring screen only declines, the Call button
opens the official apps.

Recommended next step if the owner wants the trial: supply `telegramApiId`/`telegramApiHash` for test servers, run `scripts/build-tdlib.sh`, and
give the trial its own checkout of the Telegram-Android source with submodules on the home disk (not in this repo).
