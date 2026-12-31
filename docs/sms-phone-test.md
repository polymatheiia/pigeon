# SMS phone test

Run on the owner's phone and SIM, with the owner present. Until it passes, `smsRole` stays off by default and no
normal build offers the switch.

## Before

- Build `./gradlew assembleRelease -PsmsRole=true`. A debug build has another signer and cannot go over the
  installed app.
- Compare the signer with the APK now on the phone: `apksigner verify --print-certs <apk>` for both.
- Install with `adb install -r <apk>`. **Never uninstall** to get past an error: that deletes every account, key
  and message.
- Every later build for this phone needs `-PsmsRole=true` as well, or Android takes the SMS role away.
- Keep the old SMS app installed.
- Two SIMs: the chooser is tested with faked SIMs only, so the two-SIM section below is its first real run.

## Turning it on

1. Settings, "Use Pigeon for SMS". If Android refuses because the app was installed from a file, open the app's
   info page, menu, "Allow restricted settings", and try again (Android 13 and later).
2. Allow contacts and phone when asked. Contact names show without a restart.
3. Pigeon appears as the SMS app in Android's default apps. Old texts and picture messages show.

## Texts

- Receive: a short text, a long one in parts, non-Latin letters, a named sender, a short code.
- One-time code: it arrives at once, not hours later (Android 17 delays codes for some apps).
- Send: a short and a long text. With aeroplane mode on, a text shows as failed and can be sent again.
- Reply to a call with a text, from the call screen.
- Restart the phone, do not unlock, and have a text sent to it. It is there after unlocking.
- Lock screen: the notification shows no text by default.

## Picture messages

- Receive and send a photo, alone and with words. Send a large photo: it is scaled to the carrier's limit.
- A file over the limit is refused with the reason.
- With mobile data off, a received picture message waits with a retry button; with data on, retry works.
- A group message: it arrives as a group, and a reply reaches everyone. If the SIM does not give its own number,
  a group that came in is refused for replies, with a reason.
- Pigeon sends without a SMIL part: the receiving phone shows the words and the picture.
- Pigeon acknowledges downloads: the carrier does not announce the same message again.

## Merged threads

- A person with SMS and another network: a reply goes to the other network until SMS is picked on the chip, also
  from a notification of a text.

## Two SIMs, if present

- A text to each SIM is answered from that SIM; the chip beside the box names it.
- Choose the other SIM in a thread: the next text goes from it. After a new text arrives, the chip follows that one.
- With "ask every time" set for SMS in Android, a new chat still names a SIM and sends from it.
- A reply from a notification and a picture message go from the SIM the chip names.

## Turning it off

1. Settings, "Change in Android settings", choose the old SMS app.
2. SMS disappears from Pigeon; the old app has every message, those from Pigeon's time included.
3. Open a chat that was by SMS from an old notification: Pigeon says why it cannot send.
