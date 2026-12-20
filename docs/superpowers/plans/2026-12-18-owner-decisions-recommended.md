# Owner decisions: recommended answers (nothing acted on)

Written 2026-12-18 so each can be answered in one word. None of these has been built or assumed.

## 1. Pins and snoozes keyed per person (R27 Q#2)
Today they are keyed by chat in Messenger's store and "shared across a person's chats". Keying by person changes `um_pin`/`um_snooze` and the backup format.
Recommend: **yes, but later**, with candidates 2 and 5 (the person registry), because the key then comes from the registry. Until then keep chat keys. Cost of waiting: pins on one chat of a merged person may look unpinned if the person's chats change.

## 2. Pictures of people the network already named (`review-fixes-open-questions.md`)
Option 1 stores the mxc URI when `SetAvatarURL` is called and lets `fetchPicture` read it; it needs a column in `um_mx_profile` and a backup decision. Option 2 leaves such people without a picture.
Recommend: **option 1**, with the column added by a migration and left out of the backup (a picture is cheap to fetch again). Reason: the people you talk to most are the named ones, and today they can never get a picture.

## 3. Dropping the scheduled `replyTo` column
Scheduled messages are text only; the column is unused by the app.
Recommend: **drop it**, in the migration that follows the next schema change, and remove it from the backup extras. Keep it only if scheduled replies are planned soon.

## 4. Push and PR (R16)
Recommend: push `one-thread` and open the PR **after batches 2 to 4 land and one full instrumented run is green**. Review the PR diff against `origin/main`, not local `main`, which is stale.

## 5. Calls (R17), nine decisions in `2026-12-17-calls.md`
Recommend: Telegram-only in-app calls, and no call stanza ever from WhatsApp or Meta clients; use test servers first; add `CAMERA`, full-screen intent and foreground-service permissions only when building calls; the call button opens the official app for other networks; no real call until the manual deep-link test on the M31 passes. Build nothing before you answer.

## 6. Scheduled message restored from a backup
A pending scheduled message restored from a backup will send at its time, so it is sent twice if the old phone still runs.
Recommend: restore scheduled messages as **held** (not pending), so the owner confirms each one.
