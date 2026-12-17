# Login web view fingerprint

Read this before the live run (Task 10).

**Short version:** the request headers that name the browser now match the engine's.
The web view still looks like an Android web view on a phone, in ways the app cannot
remove. The clearest is that every request carries the app's package name.

## How this was measured

`FingerprintTest` opens the real login screen on a page served from `127.0.0.1` and
logs what arrives. Emulator: Android 37, x86_64, Android System WebView 145.0.7632.218,
airplane mode. Nothing was sent to Meta.

These are the emulator's results. The phone is covered in the next section.

## On the phone (M31, 2026-12-13)

System WebView 148.0.7778.178 reports `USER_AGENT_METADATA` as unsupported, so the app cannot
override the brand hints there. The user agent is the engine's, but `sec-ch-ua` and
`navigator.userAgentData` say `Android WebView` 148, mobile, Android. `FingerprintTest` fails on
the phone for this reason. The "matches" list below holds on the emulator only.
**Do not use "In this app" on this phone.**

## What matches the engine

`User-Agent`, `sec-ch-ua`, `sec-ch-ua-full-version-list`, `sec-ch-ua-platform`,
`sec-ch-ua-platform-version`, `sec-ch-ua-mobile`, `sec-ch-ua-model`,
`sec-ch-prefers-color-scheme` (light on the emulator), `navigator.userAgent`, and the
brands, versions and platform in `navigator.userAgentData`.

## What differs

| Signal | Login web view | Engine, or the browser it claims to be | Can the app change it? |
|---|---|---|---|
| `X-Requested-With` | `dev.quemachine.unifiedmessenger`, every request | not sent | No. This WebView does not support the removal API. Changing the value was not tried. |
| `navigator.platform` | `Linux armv81` | user agent says `Linux x86_64` | No setting for it |
| Touch | 5 touch points, touch events, coarse pointer | a desktop without a touchscreen reports none | No setting for it |
| `screen`, `devicePixelRatio` | 412x915, 2.625 | engine sends `dpr: 1` | No setting for it |
| `viewport-width` | 980 (on the test page) | engine sends 1920, its default | Not attempted |
| `Accept-Language` | the app's language (`pl-PL,pl;q=0.9,...` when set to Polish) | engine sends `en-US,en;q=0.9` | Yes, by fixing the app's language to en-US (Android 13+) |
| Real browser version | WebView 145, visible to scripts through missing features | claims 157 | Only by updating the phone's WebView |
| `window.chrome`, `navigator.plugins` | absent, 0 | desktop Chrome normally has both | No setting for it |
| WebGL renderer | the device's graphics chip (SwiftShader here) | a desktop graphics chip | No setting for it |

The rows saying what desktop Chrome or a desktop machine reports are general knowledge;
no desktop Chrome was measured for comparison.

## Changed during this check

- `sec-ch-ua-form-factors` said `"Mobile"` under a desktop user agent. It now says `"Desktop"`.
- The code that was meant to remove `X-Requested-With` did nothing. It is gone.

## Not measured

- TLS and HTTP/2 fingerprints. The test page is plain HTTP/1.1. The engine imitates
  Chrome's TLS hello; the web view uses its own network stack.
- Whether Meta looks at any of this.

## Choices before the live run

1. **Log in with the web view as built.** No more work. Meta can see that an Android app's
   web view claims to be desktop Linux Chrome, and then that the engine, with the same
   cookies, does not look like it.
2. **Log in with desktop Chrome on the laptop and move the three cookies (`xs`, `c_user`,
   `datr`) to the phone.** The login then comes from a real desktop Linux Chrome, which is
   what the engine claims to be. It needs new code to take the cookies in without leaving a
   plaintext copy, and the history PIN step still has to work after it.
3. **Set the app's language to en-US** in addition to either. It removes one difference.

Recommendation: 2, given that the account was recently suspected of being hacked.

**Chosen (2026-12-13): 2**, over adb. The design is
`docs/superpowers/specs/2026-12-13-cookie-transfer-design.md`. The web view (1) stays as the
other button on the login screen.

## Logging in from the computer

1. Log in to Facebook in Chromium on the laptop. **Do not click Log out afterwards:** that ends
   the session the phone is using.
2. Connect the phone by USB, or by its Tailscale address. Other adb-over-TCP is refused: it is
   not encrypted.
3. **Put the phone online first.** The engine tries the login as soon as the cookies arrive; if it
   cannot reach Messenger it halts until the app restarts (force-stop it in Android settings), and
   the cookies have to be sent again. Any other login failure halts until the app's data is cleared.
4. Close Chromium completely.
5. In the app: Log in, then "From a computer". A 6-digit code appears. It works for 2 minutes,
   while that screen stays open.
6. On the laptop: `scripts/send-login.py` (add `--serial` if several devices are connected),
   then type the code.

Checked end to end on the emulator in airplane mode with a made-up profile: the engine got the
cookies, and no value showed up in logcat or in the app's files. It has not run against a real
profile or a phone.
