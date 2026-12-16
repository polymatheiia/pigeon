# Notes

## Milestone 1 live run

- Start date: 2026-12-13 (login from the computer on the M31).
- Passes after two quiet weeks of normal use: 2026-12-27 at the earliest.
- Checked: conversations appear, old encrypted chat loads, `engine.log` has no message text.
- Checked 2026-12-13 (owner's report): a sent message got a reply.
- Checked 2026-12-13 (owner's report): `engine.log` has no text of that send or reply; no warning.

## Milestone 2

- Checked 2026-12-14 on the emulator (debug build, no login): after `kill -9` the process was
  back in 3 s with the service in the foreground.
- Checked 2026-12-14: after a reboot (`svc power reboot`) the service ran without the app being
  opened. `adb reboot` skips the framework shutdown: run seconds after a first launch it lost
  the record of that launch, and Android sends a never-opened app no boot broadcast.
- Not checked here: whether /e/OS keeps the service alive overnight.

## Telegram

Built against fakes only (plan `docs/superpowers/plans/2026-12-15-telegram.md`): TDLib has not been built or run,
no api_id exists, nothing was logged in, and nothing from this branch is on the phone.

- Checked 2026-12-15 on the emulator (`FakeTd` standing in for TDLib's JSON interface): the login steps and
  their refusals (wrong code, wrong password, flood wait, unsupported steps, a revoked session that stops Telegram
  and never logs in again), the chat list (people, groups, Saved Messages; channels, bots, archived and secret
  chats hidden; forums readable, not sendable), unread, mute and the mention exception, requests, history and
  paging, send and retry, read receipts (none for a request), live events and notifications (own messages, edits,
  history loads, muted chats, requests and the thread on screen post nothing; a reply goes to Telegram and not to a
  Messenger chat with the same id), media in both directions, search, new chats and groups, the stop of Telegram
  leaving Messenger running, and online only while a screen is shown.
- Mutation-checked (code broken, test failed, code restored): the message-id codec, the forum refusal, the request
  rule, the notify flag, the revoked-session stop, the reply routing.
- Not checked, because it needs TDLib and a live account: that the JSON field names match the pinned TDLib
  (`ba53e6a`): the plan's earlier tasks took them from `td_api.tl`, but the history, send, resend, file, search and
  group requests were written from memory and not compared against the file; the order in which TDLib sends a new
  message, the last message and the unread count (the app does not depend on it); that a muted group's replies to
  the owner count as mentions; what `openChat` does for a chat that is no contact's; whether `optimizeStorage`
  keeps the cache where the app expects it; that the recorder's `audio/mp4` shows in Telegram as an audio file;
  the real transport (`TdJson`, by reflection) and the build script (`scripts/build-tdlib.sh` only has a dry run).
- The ESP, UKI and the phone were not touched. `scripts/test_build_tdlib.sh` passes; Go `vet` and `test -race` pass
  (`core`'s `TestSendWarningHalts` fails when the machine is busy, also on the base commit, and passes alone).
