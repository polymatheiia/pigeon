# Cookie Transfer Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** A script on the laptop hands Chromium's Facebook session to the app on the phone over adb.

**Architecture:** The login screen asks first how to log in. "From a computer" listens once on an abstract socket named with a 6-digit code; `scripts/send-login.py` reads three cookies from Chromium's store and sends them through `adb forward`. The app passes them to the existing `submitCookies`. The engine does not change.

**Tech Stack:** Python 3 (`cryptography`, `secretstorage`, `pytest`, all installed), Kotlin, Android `LocalServerSocket`.

**Spec:** `docs/superpowers/specs/2026-12-13-cookie-transfer-design.md`

## Global Constraints

- **The owner's phone is connected to adb (`100.64.0.1:5555`).** Every gradle and adb command targets the emulator: `ANDROID_SERIAL=emulator-5554` or `adb -s emulator-5554`. Nothing is installed, tested or cleared on the phone.
- Emulator: `~/Android/Sdk/emulator/emulator -avd um -no-window -no-audio`, in airplane mode (`settings get global airplane_mode_on` prints `1` before any test). Stop it when done.
- **Never run the script against the real profile, and never read `~/.config/chromium/Default/Cookies` or the keyring.** Only the owner does that. Tests use made-up databases.
- Nothing contacts Meta.
- `c_user`, `xs` and `datr` never reach the clipboard, a file, the screen, a log, a command line or an error message.
- `minSdk` 29. No new app dependencies or permissions. No `sudo`.
- Show the diff before each commit.

## Review Focus

- Expired cookies (Chromium was logged out long ago): refused on the laptop, since a failed login halts the engine (Task 1).
- The phone's screen turns off or the app is left while the code is being typed: the screen stays on, leaving closes the socket, the script says nothing is listening (Tasks 1, 3).
- A wrong code typed: one plain sentence, no traceback (Task 1).
- Phone and emulator both connected: refused until `--serial` names one (Task 1).
- "From a computer" chosen, cancelled and chosen again: a new code, the old socket gone (Task 3).

## File Structure

```
scripts/send-login.py          read three cookies, send them (Task 1)
scripts/test_send_login.py     its tests and the made-up database (Task 1)
android/.../ComputerLogin.kt   the one-shot socket (Task 2)
android/.../ComputerLoginTest.kt
android/.../LoginActivity.kt   choice and code screen (Task 3)
docs/webview-fingerprint.md    the chosen way (Task 4)
```

---

### Task 1: Laptop script

**Files:** Create `scripts/send-login.py`, `scripts/test_send_login.py` (loads the script with `importlib.util.spec_from_file_location`).

**Interfaces (produces):**
```python
class Refused(Exception): ...            # message is safe to print
def chromium_running(profile: Path) -> bool
def check_device(serial: str, devices_l: str, run=subprocess.run) -> None
def pick_device(serial: str | None, devices_l: str) -> str
def read_cookies(db: Path, keyring_password: Callable[[], bytes]) -> dict[str, str]
def send(code: str, cookies: dict[str, str], serial: str, run=subprocess.run) -> None
def main(argv: list[str]) -> int         # --serial S, --profile DIR (default ~/.config/chromium)
# in the test file:
def make_db(path, rows: dict[str, str], *, expires_utc=FUTURE, version=24, prefix=b"v10", password=b"peanuts") -> None
```

Values the code must use:
- Database `<profile>/Default/Cookies`, opened `file:…?mode=ro`. Only rows with `host_key = '.facebook.com'` and `name in ('c_user','xs','datr')`.
- `encrypted_value`: prefix `v10` or `v11`; AES-128-CBC, IV 16 spaces, PKCS7; key `PBKDF2-HMAC-SHA1(password, b"saltysalt", 1 iteration, 16 bytes)`. `v10` password `peanuts`; `v11` from the keyring, `secretstorage.search_items(conn, {"application": "chromium"})`.
- `meta.version >= 24`: the plaintext starts with `SHA256(host_key)`; check it and strip it.
- `expires_utc` counts microseconds from 1601-01-01; `0` means no expiry.
- Running Chromium: `<profile>/SingletonLock` is a symlink to `host-pid` with that pid alive.
- Allowed devices: a line of `adb devices -l` with `usb:`; an `emulator-*` serial; an `ip:port` serial in `100.64.0.0/10` for which `ip route get <ip>` names `dev tailscale0`.
- Socket: `adb -s S forward tcp:0 localabstract:um-login-<code>` prints the port; always `forward --remove tcp:<port>` afterwards. Send one JSON line, read one line with a 30 s timeout. `ok` prints `Sent. The phone shows the result.`

- [ ] **Step 1: Write the failing tests**

```python
VALUES = {"c_user": "100SECRET", "xs": "7%3ASECRETxs", "datr": "SECRETdatr"}

def test_reads_the_three_cookies(tmp_path):
    make_db(tmp_path / "c", {**VALUES, "sb": "other"})
    assert mod.read_cookies(tmp_path / "c", lambda: b"unused") == VALUES

def test_reads_a_keyring_encrypted_database(tmp_path):
    make_db(tmp_path / "c", VALUES, prefix=b"v11", password=b"from-keyring")
    assert mod.read_cookies(tmp_path / "c", lambda: b"from-keyring") == VALUES

@pytest.mark.parametrize("rows, kwargs, says", [
    ({"c_user": "1", "datr": "2"}, {}, "xs"),            # missing
    (VALUES, {"expires_utc": 1}, "expired"),
    (VALUES, {"password": b"wrong", "prefix": b"v11"}, "decrypt"),
])
def test_refuses_bad_cookies(tmp_path, rows, kwargs, says):
    make_db(tmp_path / "c", rows, **kwargs)
    with pytest.raises(mod.Refused, match=says) as e:
        mod.read_cookies(tmp_path / "c", lambda: b"peanuts")
    assert "SECRET" not in str(e.value)

def test_open_browser_is_refused(tmp_path):
    (tmp_path / "SingletonLock").symlink_to(f"host-{os.getpid()}")
    assert mod.chromium_running(tmp_path)

def test_devices():
    listing = ("List of devices attached\n"
               "R58 device usb:1-2 model:A\n"
               "100.64.0.1:5555 device model:B\n"
               "192.168.1.20:5555 device model:C\n")
    route = lambda dev: lambda *a, **k: subprocess.CompletedProcess(a, 0, f"x dev {dev} src y", "")
    mod.check_device("R58", listing)
    mod.check_device("100.64.0.1:5555", listing, route("tailscale0"))
    for serial, dev in [("192.168.1.20:5555", "wlan0"), ("100.64.0.1:5555", "wlan0")]:
        with pytest.raises(mod.Refused, match="not encrypted"):
            mod.check_device(serial, listing, route(dev))
    with pytest.raises(mod.Refused, match="--serial"):
        mod.pick_device(None, listing)
```

Also `test_send`: a fake `run` that answers `forward tcp:0` with the port of a local test server and records every command. Assert: the server got exactly one line equal to `VALUES` as JSON; a `forward --remove` ran; no recorded command contains `SECRET`. Server closes without reply → `Refused` matching `nothing is listening`, remove still ran. Server replies `error: missing` → `Refused` containing it. A code that is not 6 digits → `Refused`, no command run.

Also `test_main_prints_no_value`: `main` with a fake database and a failing device check; `capsys` output has no `SECRET`, exit code 1, no traceback.

- [ ] **Step 2:** `python3 -m pytest -q scripts/test_send_login.py` — fails (no module).
- [ ] **Step 3:** Implement. `main` order: Chromium closed, device, cookies, then ask `Code shown on the phone: `, then send. `Refused` prints its message and returns 1.
- [ ] **Step 4:** Same command passes.
- [ ] **Step 5:** `git commit -m "feat: script that sends Chromium's Facebook cookies to the phone"`

### Task 2: One-shot socket

**Files:** Create `android/app/src/main/java/dev/quemachine/unifiedmessenger/ComputerLogin.kt`, `android/app/src/androidTest/java/dev/quemachine/unifiedmessenger/ComputerLoginTest.kt`.

**Interfaces (produces):**
```kotlin
/** adb's shell, or root. */
fun isAdb(uid: Int): Boolean

class ComputerLogin(
    private val required: List<String>,          // cookie ids that must be non-empty
    private val allowed: (Int) -> Boolean = ::isAdb,
    private val timeoutMS: Long = 120_000,
    private val done: (Result<Map<String, String>>) -> Unit,  // once, off the main thread, never after close()
) : AutoCloseable {
    val code: String            // 6 digits, SecureRandom, zero-padded
    fun start()                 // listens on abstract "um-login-$code"; throws IOException
    override fun close()
}
```
- A peer whose uid is not allowed (`peerCredentials.uid`) is closed unread; listening goes on.
- The first allowed peer ends listening, whatever it sends. One line, at most 8192 bytes, read timeout 10 s, a JSON object of strings. Reply `ok\n` or `error: <fixed text>\n`.
- `LocalServerSocket.close()` does not wake `accept()`: call `Os.shutdown(server.fileDescriptor, OsConstants.SHUT_RDWR)` first.

- [ ] **Step 1:** `engine/build-aar.sh` (the library predates the attachment fix).
- [ ] **Step 2: Write the failing tests.** Helper `send(code, line): String` connects a `LocalSocket` to `um-login-$code`, writes, returns what it reads until EOF (a reset counts as the end). `me = { uid: Int -> uid == Process.myUid() }`.
  - `onlyAdbMaySend`: `isAdb(2000)`, `isAdb(0)`, not `isAdb(Process.myUid())`. With the default `allowed`, `send` returns `""`, `done` not called, and a second connect still succeeds.
  - `deliversOneMessage`: `allowed = me`; reply `"ok\n"`; `done` gets the map; a later connect throws `IOException`.
  - `refusesBadMessages`, a new instance for each of `not json SECRET`, `["SECRET"]`, `{"c_user":"SECRET"}`, `{"c_user":"1","xs":"","datr":"SECRET"}`, a 9000-byte line: reply starts `error:` and has no `SECRET`; `done` gets a failure.
  - `givesUpAfterTheTimeout`: `timeoutMS = 300`; `done` gets a failure; connect throws.
  - `closeStopsListening`: `close()`; connect throws; `done` never called.
- [ ] **Step 3:** `cd android && ANDROID_SERIAL=emulator-5554 ./gradlew :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=dev.quemachine.unifiedmessenger.ComputerLoginTest` — fails to compile.
- [ ] **Step 4:** Implement.
- [ ] **Step 5:** Same command: 5 tests pass.
- [ ] **Step 6:** `git commit -m "feat: one-shot socket for a login from the computer"`

### Task 3: Choice and code screen

**Files:** Modify `LoginActivity.kt`, `res/values/ids.xml` (add `login_code`), `LoginScreenTest.kt`, `FingerprintTest.kt`.

**Interfaces:**
- Consumes: `ComputerLogin`, `isAdb` (Task 2).
- Produces: `LoginActivity.allowSender: (Int) -> Boolean` in the companion, default `::isAdb`, for tests.

Behavior:
- A `cookies` step shows two buttons, `From a computer` and `In this app`. No `WebView` exists until the second is tapped.
- `From a computer`: text `On the computer, run scripts/send-login.py and type this code:`, the code in `R.id.login_code`, a `Cancel` button; `FLAG_KEEP_SCREEN_ON` while shown.
- A delivered map goes to `submitCookies(JSONObject(map), step.userAgent)`, as the web path does.
- A failure shows its message (`Nothing came from the computer.` or `The computer's message was not understood.`) above the two buttons.
- `Cancel`, `onPause` and a halt close the socket; the first two show the two buttons again.

- [ ] **Step 1: Write the failing tests** in `LoginScreenTest`:
  - `nothingLoadsBeforeTheChoice`: `LocalServer` cookie step; `shows("In this app")`; after 1 s `server.requests` is empty. Still empty after `From a computer`, and the code matches `\d{6}`.
  - `aLoginFromTheComputerReachesTheEngine`: `allowSender` = own uid (restore it in `finally`); send `{"xs":"secret"}` to the shown code; `fake.loginAnswers[0]` has `xs`, `fake.loginAgent == "Agent/1.0"`, `Restore` is shown.
  - `leavingClosesTheSocket`: `screen.moveToState(Lifecycle.State.CREATED)`; connect throws; back to `RESUMED` shows `From a computer`; choosing it again gives a different code.
  - In `walksThroughTheStepsAndKeepsNoCookies`, `aBusyPageLeavesNoCookie` and `FingerprintTest`, tap `In this app` first.
- [ ] **Step 2:** The Task 2 command with `class=dev.quemachine.unifiedmessenger.LoginScreenTest` — the new tests fail.
- [ ] **Step 3:** Implement in `LoginActivity`, building the views in code like `stepForm`.
- [ ] **Step 4:** `ANDROID_SERIAL=emulator-5554 ./gradlew :app:connectedDebugAndroidTest :app:assembleRelease` — all pass.
- [ ] **Step 5:** `git commit -m "feat: choose to take the login from a computer"`

### Task 4: End to end, and docs

**Files:** Modify `docs/webview-fingerprint.md` ("Choices before the live run"), `HANDOFF.md`.

This is the only check of a real `adb` sender against the default `isAdb`.

- [ ] **Step 1:** Emulator in airplane mode. `adb -s emulator-5554 shell pm clear dev.quemachine.unifiedmessenger`, then `ANDROID_SERIAL=emulator-5554 ./gradlew :app:installDebug`.
- [ ] **Step 2:** In the scratchpad, make `profile/Default/Cookies` with `make_db` and values containing `E2EMARKER`.
- [ ] **Step 3:** Open the app, log in, choose `From a computer` (`uiautomator dump`, `input tap`). Run `scripts/send-login.py --serial emulator-5554 --profile <scratchpad>/profile` and give it the code.
  Expected: `Sent. The phone shows the result.`, and the app shows `Stopped: …` (the engine got the cookies and has no network).
- [ ] **Step 4:** No leak: `adb -s emulator-5554 logcat -d | grep -c E2EMARKER` prints `0`; `adb -s emulator-5554 shell run-as dev.quemachine.unifiedmessenger grep -rl E2EMARKER .` prints nothing; `adb forward --list` is empty.
- [ ] **Step 5:** `pm clear` again, stop the emulator. Update the two documents: the way chosen, how to run the script, do not log out in Chromium.
- [ ] **Step 6:** `git commit -m "docs: how to log in from the computer"`
