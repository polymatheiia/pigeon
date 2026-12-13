# Design: take the login from the laptop

## Intent
Log in to Facebook in Chromium on the laptop and hand that session to the app on the phone. The login then
comes from a real desktop Linux browser, which is what the engine claims to be
(`docs/webview-fingerprint.md`).

## Goals
- `c_user`, `xs` and `datr` reach the phone without touching the clipboard, a file, the screen or a log.
- Nothing on the phone contacts Meta before the owner chooses how to log in.
- The history PIN step works as it does now.

## Not goals
- Other browsers, other sites, Messenger-only accounts.
- Refreshing a session later without the owner running the script.

## Approaches
- **A, adb to a one-shot socket (chosen).** No camera, clipboard or file. Needs adb and the most new code.
- **B, QR code.** No adb, but camera permission, a QR library, and the session visible on screen.
- **C, paste or type fields.** Least code, but `cliphist` writes pasted values to disk.

## Design
**App.** The cookie step opens on two choices, "From a computer" and "In this app". The web view is created
only for the second; today it loads as soon as the screen opens.

"From a computer" shows a 6-digit code and listens on the abstract socket `um-login-<code>`:
- only while that screen is in the foreground, for at most 2 minutes;
- connections from any user other than the adb shell (or root) are closed unread;
- one JSON line of at most 8 KB in, one line back (`ok`, or an error that repeats no value);
- the first message from the shell closes the socket, whether or not it parses.

The cookies go to `submitCookies` with the step's user agent, as the web view path does. The engine does not
change.

**Script** (`scripts/send-login.py`, run by the owner):
1. Refuses to run while Chromium is open.
2. Refuses a device that is neither on USB nor on a Tailscale address: plain adb over TCP is not encrypted.
3. Reads only the three cookies from `~/.config/chromium/Default/Cookies`, read-only, and decrypts them with
   the key from the keyring. Stops if any is missing.
4. Asks for the code, sends through `adb forward`, removes the forward, prints only the result.

## Constraints and accepted limits
- The code keeps another app on the phone from claiming the socket name first and receiving the cookies.
- While the forward exists, another program on the laptop could connect through it. The window is seconds.
- Chromium keeps its copy, encrypted by the keyring. Logging out there ends the phone's session too.
- Chromium is version 158; the engine claims 157. The version is a constant upstream. Left as is.
- Java strings holding the cookies cannot be wiped, as on the web view path.

## Tests
- Script: a fake cookie database with a known key; missing cookie, open browser and unsafe device refused; no
  value in any output.
- App, on the emulator with the fake engine: no web view before the choice; a non-shell connection gets
  nothing; a message from `adb` reaches the engine; bad and oversized input is refused; leaving the screen
  closes the socket.

## Left to the builder
Wording and layout of the two choices and the code screen, and how the script detects a running Chromium.
