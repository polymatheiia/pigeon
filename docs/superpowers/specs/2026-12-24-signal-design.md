# Signal

Owner's decisions (2026-12-24): one Signal account at first; login by a QR code that this phone shows and the phone with
Signal scans; the history handed over is wanted; the risk of a third-party client is accepted and said in one line before
the login. The owner does every real login by hand.

## Slot
`signal`, the only one of its kind, with its own directory `filesDir/signal`, database key `filesDir/signal.key` and
marker, as other added accounts. Room for one: once added, no second one is offered.

## Engine
`engine/build-aar.sh` with `SIGNAL=1` has Signal (libsignal from `scripts/build-libsignal.sh`). Only that build has
`openSignal` and `signalQR`, so the app reaches both by name and hides Signal (screens, colours, accounts) where they are
missing. Files of an account stay then. `SetTempDir(cacheDir)` is called once, before any engine opens.

## App
- **Accounts.** A heading "Signal": the account, its state, its one step, Log out, Remove, as the others. A log out that
  Signal did not confirm says to remove the device in Signal on the phone.
- **Linking screen.** First the explanation that the phone with Signal has to see this screen, so a second phone or a
  second screen is needed; the risk line; "Show the code". Nothing reaches Signal before that tap. Then the QR code, with
  `waitLogin` at once after every step; a new code replaces the old. The wait belongs to no screen, so it survives the
  screen being rebuilt; closing the screen cancels it. The display stays on. It ends on "complete". Every failure is said
  in plain words; the pairing limit says when to try again.
- **Sealing.** The linking screen is sealed like every screen, by the switch in Settings, and not always like the code
  screens of the other logins: with Signal on the same phone, the code must be shown on a second screen, which a sealed
  window cannot be.
- **Stops.** `signal-logged-out`, `signal-not-logged-in`: link again. `signal-connection-failed`: Reconnect.
  `signal-rate-limited`, `rate-limited`, `client-outdated`, unknown codes: "I checked the account, start again".
- **History.** The Accounts screen says while it is pending, when it failed (with "Try again") and when the phone sends
  none. Asking for older messages meanwhile says that they are still coming.
- Signal's chats are end-to-end encrypted, groups too. Voice messages are AAC, files up to 100 MB. Its colour is a blue,
  its mark "S".

## Backup
As for the other networks: chats, messages, files and links are backed up under the scope `signal`. The login, the
identity and session keys are in Signal's own tables, which the backup never reads, and Android's own backup and device
transfer are off for the whole app: keys copied to a second phone would break the sessions. A restored phone is linked anew.

## Not in this part
More than one account; calls; opening the Signal app from the Call button.
