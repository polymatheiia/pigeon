# SMS and picture messages: design

2026-12-31. Status: approved by the owner.

"(owner)" marks what the owner decided. "(call)" marks what was filled in and can be overturned.

## Intent

Texts join the one inbox, and a person's texts sit in the same thread as their other chats. Pigeon
**replaces** the phone's SMS app: it is the default SMS app **(owner)**.

## Goals

- Receive, show, notify and send SMS and picture messages (MMS), group MMS included.
- Show the history already on the phone, at once.
- Delete and mark read for the whole phone, as the default app.

## Non-goals (first version)

- RCS. Android gives other apps no API for it. RCS should be turned off in the old app before
  switching, or some senders may keep sending there.
- Scheduled SMS. The app has no scheduler that a source without one gets for free **(call)**.
- SMS in Pigeon's backup or under its sealing. Another export can be added later **(call)**.
- Editing the SIM's own message storage; cell broadcast settings.

## Anti-goals

- A message that reached the phone and is not in the store.
- A message sent twice, or sent as SMS without the owner choosing SMS.
- A broken SMS path that takes the other networks down, or the other way round.

## Constraints

- Public AGPL-3 repo. No real numbers or message text in code, tests or docs.
- minSdk 29, targetSdk 37.
- Only the default SMS app can write the SMS store, and it alone receives `SMS_DELIVER` and
  `WAP_PUSH_DELIVER`; it must write what arrives ([Telephony][t], [Intents][i]).

## Approaches

**Replace or sit alongside.** Alongside (read and send, another app stays default) is less code and
cannot lose a text. Replace gives one app and one notification and needs picture-message download,
call-screen replies and all writing. Alongside was recommended; the owner chose **replace**.

**Where messages live.** A: Android's SMS store is the only copy. History appears at once, leaving
loses nothing, but sealing and backup do not cover SMS. B: also copy into the engine's store. Same
features as the other networks, but two copies to keep in step, and sealing one protects little.
The owner chose **A**.

## Design

### Pieces (all Kotlin)

- `NetworkKind.SMS`, one account, no login, not backed up, not warned of **(call)**.
- `SmsSource : Source, Searchable` over `content://sms`, `content://mms`, threads.
- `SmsStore`: every read and write of the store. `SmsDeliverReceiver`, `MmsDeliverReceiver`,
  send-result receivers, a compose activity for `sms:`, `smsto:`, `mms:`, `mmsto:`, and a
  `RESPOND_VIA_MESSAGE` service.
- MMS message format: the PDU parser and composer from Android's open source (Apache 2.0), copied in
  with their notices, because apps cannot call the platform's own.
- Contact names and pictures from the phone's contacts (`READ_CONTACTS`), new to the app.

The four components and their permissions are those listed in [Telephony][t]. The role is asked for
with `RoleManager.ROLE_SMS` ([RoleManager][r]), then the permissions.

### Receiving

1. The receiver writes the message to the store, then tells the source and notifies. It needs no
   engine, vault or app lock, and does no network work before the write.
2. If the write fails, notify anyway, with a notice that it was not saved, and keep the raw message
   in a private file for a retry at next start **(call)**.
3. MMS: store the "waiting to download" entry first, download with
   `SmsManager.downloadMultimediaMessage`, then store the parts. A failed download stays in the
   thread with a retry button. This needs mobile data.
4. Every notification follows the app's quiet rule, so codes do not show on the lock screen by
   default.

### Identity, order, contacts

- Chat key: the store's thread ID, which Android does not reuse after deletion ([Threads][h]).
- Message ID: `s<id>` or `m<id>`, since the two tables number separately. MMS dates are in seconds and
  SMS in milliseconds; pages merge both by (time, ID).
- `Chat.phone` is the number in `+` and digits form when it converts for the SIM's country, so the
  existing "same phone number" suggestion works. Short codes and named senders keep their text, are
  never suggested for linking, and named senders cannot be replied to.

### Sending

- Long text goes as parts; the message is "sent" when all parts are, "failed" if any fails.
- A message is written as pending before it is handed over. After the process dies, a message still
  pending after ten minutes shows as failed. Nothing is resent without the owner **(call)**.
- Pictures are scaled to the carrier's size limit; a file that cannot fit is refused with the reason.
- Delivery reports off **(call)**.
- Two SIMs: record the SIM on each message, reply on the one that received the last message, show a
  chooser only when two are active **(call)**.
- In a merged thread SMS is an ordinary choice on the chip. A failure elsewhere never falls back to
  SMS, which is unencrypted and may cost money.
- "Reply with a text" from the call screen sends through the same path.

### Deleting and actions

`Source` has no general delete today. Add one, used by SMS only at first: delete a message or a whole
thread, with a confirmation that says it is gone from the phone. No reactions, replies, edits or
unsend. Pin, snooze, mute and archive are the app's own; the builder confirms they work by `ChatKey`
alone.

### Switching in and out

- Settings offers "Use Pigeon for SMS", saying what changes. Nothing is asked at first start.
- Not the default: the SMS network is off and hidden, and the store is left as it is **(call)**.
  Picking another app restores the old setup with all messages.
- The role is not offered in any build until picture messages receive on a real phone. Before that,
  tests grant it by `adb`.

## Test plan

**Emulator** (`adb emu sms send`): long and multipart, non-Latin, named and short-code senders,
receipt with the app stopped and locked, store write failure, send failure, process death mid-send,
paging across both tables, role taken away, call-screen reply. MMS parsing and composing from
synthetic fixtures.

**Owner's SIM, with the owner present:** MMS send and receive, group MMS, mobile data off, size limit,
two SIMs if present, receipt after a reboot before first unlock. Keep the old SMS app installed.

Order: 1 store and source, read only; 2 SMS receive and send; 3 MMS; 4 contacts, linking, delete;
5 the Settings switch.

## Not verified

- **Android 17 delays one-time-code texts by three hours for many apps.** The pages exempt "the
  default SMS assistant app, connected device companion apps, etc." and do not say "default SMS app"
  ([17][a]). Check on an API 37 emulator, holding the role, before offering the switch.
- Restricted settings for sideloaded apps (Android 13+) on the owner's phone.
- Delivery before first unlock; whether the receivers need to be direct-boot aware.
- Carrier MMS behaviour. Whether the emulator can deliver MMS at all.

[t]: https://developer.android.com/reference/android/provider/Telephony
[i]: https://developer.android.com/reference/android/provider/Telephony.Sms.Intents
[r]: https://developer.android.com/reference/android/app/role/RoleManager
[h]: https://developer.android.com/reference/android/provider/Telephony.Threads
[a]: https://developer.android.com/about/versions/17/behavior-changes-17
