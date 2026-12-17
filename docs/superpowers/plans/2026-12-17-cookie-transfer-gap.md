# Cookie transfer: spec against code

Date: 2026-12-17. Compared: `specs/2026-12-13-cookie-transfer-design.md`, `plans/2026-12-13-cookie-transfer.md`,
`scripts/send-login.py`, `scripts/test_send_login.py`, `ComputerLogin.kt`, `LoginActivity.kt`,
`ComputerLoginTest.kt`, `LoginScreenTest.kt`, `docs/webview-fingerprint.md`.
Read from source in this worktree. `python3 -m pytest scripts/test_send_login.py`: 36 passed (run now).
The Android tests were **not run** here (they need the emulator): every claim about them is from reading them.

## Not built (spec or plan asks, code does not)

Nothing in the design's Goals, Design or Constraints is missing from the code. What is left is verification and
three loose ends:

1. **Never run against a real profile or the phone.** Spec "Tests" only asks for a made-up database and the emulator,
   which exist, but `webview-fingerprint.md` says itself it "has not run against a real profile or a phone".
   Open: that Chromium 158's real `Cookies` file (meta version, `v11` keyring item, `SHA256(host)` prefix) decrypts
   with this code, and that `adb` from the laptop to the M31 over Tailscale passes `check_device`. Only the owner may
   do this (plan Global Constraints). Unverified.
2. **Plan Task 4 evidence is not in the repo.** The doc states the emulator end-to-end check was done (no marker in
   logcat, none in the app's files, no forward left). No log or script of it is committed, so it cannot be re-run
   from the repo. Unverified beyond the doc's word.
3. **Spec "adb shell (or root)" is checked by uid only.** `isAdb` accepts uid 2000 or 0. That is what the spec says.
   It does not check that the peer is the `adbd` process, which the spec does not ask for either. Not a gap against
   the spec; noted because the spec's accepted-limits list does not mention that any other app running as shell
   (none normally) could connect.
4. **Spec: "one line back (`ok`, or an error that repeats no value)".** Met. One small difference: the 8 KB limit is
   8192 bytes read *including* the newline search; a line of exactly 8192 bytes plus newline is refused. Harmless.

Plan items checked and present: Task 1 interfaces and tests (`Refused`, `chromium_running`, `check_device`,
`pick_device`, `read_cookies`, `send`, `main`); Task 2 (`isAdb`, `ComputerLogin`, `Os.shutdown` before close, 10 s read
timeout, 8192-byte cap, timeouts, first allowed peer ends listening); Task 3 (choice screen, no `WebView` until
"In this app", `FLAG_KEEP_SCREEN_ON`, close on Cancel, `onPause` and halt, new code on re-entry, `allowSender`);
Task 4 docs (`webview-fingerprint.md` section "Logging in from the computer").
Review Focus items: expired cookies refused (script), leaving closes socket (`onPause`), wrong code gives a plain
sentence, several devices need `--serial`, choose-cancel-choose gives a new code: all present in code and tests.

## Built beyond the spec

- **Instagram**: `--site instagram` with `Site` table (`sessionid`, `csrftoken`, `ds_user_id` required; `mid`,
  `ig_did` optional and dropped silently if unusable); `LoginActivity` tells which command to run per network.
  The spec lists "other sites" as a non-goal.
- **Partitioned cookies are skipped** (`top_frame_site_key = ''`), so an embed's cookie cannot replace the real one.
- **Keyring unlock**: a locked Chromium keyring item is unlocked, and a dismissed prompt is refused.
- **adb errors are reported**: `adb`'s stderr on a failed forward; a failed `forward --remove` warns but does not
  hide the phone's reply (spec only says the forward is removed).
- **A silent sender is given up** after the read timeout (`aSilentSenderIsGivenUp`).
- **Screen text** "The phone must be online, or the login stops the app." and the doc's step 3 (engine halts if it
  cannot reach the network when the cookies arrive).
- A bad message returns to the choice with the error shown (`aBadMessageSaysWhyAndAsksAgain`), not in the spec.
- Tests beyond the plan: wrong-type JSON value (`"xs":7`), partitioned cookie, missing database, stale
  `SingletonLock`, `main` for Instagram and default site, `halt closes the socket`.

## Fix made

None. No small safe fix was found; the remaining items need the owner's phone or profile.

## Owner action to close it

Run `scripts/send-login.py` once for real, on USB, with the phone online, and report the result.
