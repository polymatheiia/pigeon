# Review: Messenger Proof plan (milestone 1)

Date: 2026-12-13. Reviewer: independent adversarial review, before any code exists.
Plan: `docs/superpowers/plans/2026-12-13-messenger-proof.md`.
Spec: `docs/superpowers/specs/2026-12-13-unified-messenger-design.md`.

## How this was checked

- I fetched the pinned modules into a separate scratch module cache (`GOMODCACHE` in the session
  scratchpad, not `~/go/pkg/mod`):
  `go.mau.fi/mautrix-meta v0.2611.1-0.20261211142633-da2e1c8ec0a3` (= da2e1c8, 2026-12-11) and
  `maunium.net/go/mautrix v0.33.1-0.20261202125714-450fe6fead9e`. mautrix-meta's own `go.mod`
  requires exactly that mautrix-go version, so the two pins agree.
- I read the upstream source. Below, `X/` means `maunium.net/go/mautrix@…450fe6fead9e/` and `M/`
  means `go.mau.fi/mautrix-meta@…da2e1c8ec0a3/`.
- I wrote my own type-check programs against the modules (they were compiled, never run):
  - a stub `MatrixConnector` + `MatrixAPI`;
  - `bridgev2.NewBridge(..., commands.NewProcessor)`;
  - the plan's `BridgeConfig` and backfill values;
  - `connector.ExampleConfig` unmarshal;
  - `BackfillTask.GetNextForPortal`, `Upsert` and `WakeupBackfillQueue(&ManualBackfill{…})`;
  - the `LoginProcessCookies` and `LoginProcessUserInput` assertions on `*connector.MetaCookieLogin`;
  - `QueueMatrixEvent`.

  All of these compile once the fix in B1 is applied. I also cross-compiled the whole graph for
  `android/arm64` with NDK 30 clang (API 29). That worked: cgo sqlite, quic and utls all build, and
  the unstripped binary is 52 MB.
- I ran `gomobile bind` on a throwaway minimal package to test the Task 8 command.
- Toolchain on quemachine:
  - Go 1.27.4 and NDK 30.0.16248370 are installed.
  - Platform android-37 and build-tools 36/37 are installed.
  - JDK 21 and 27 are installed; 27 is the default.
  - adb is installed, and `/dev/kvm` is usable.
  - gomobile and gobind are in `~/go/bin`, which is **not on PATH**.
  - There is **no emulator, system image or AVD** anywhere.
  - `unshare -rn` works for the unprivileged user.
- Nothing was run against Meta. No upstream code was executed.

---

## Blockers

### B1. Task 7 (line 195, "Add the pinned modules"): mautrix-meta does not compile as a dependency without a `replace`

- **What is wrong:** mautrix-meta's `go.mod` ends with
  `replace github.com/imroc/req/v3 => github.com/beeper/req/v3 v3.0.0-20261112020631-42bebc180e13`
  (see `M/go.mod`). Go ignores `replace` directives in dependencies. So `engine/go.mod` resolves
  upstream `imroc/req v3.56.0`, which does not compile against the `quic-go`/`qpack` versions that
  mautrix-meta requires.
- **Evidence:** a scratch module that imports `go.mau.fi/mautrix-meta/pkg/connector` failed with
  `imroc/req/v3@v3.56.0/internal/http3/transport.go:102:41: undefined: quic.ConnectionTracingID`,
  plus `too many arguments in call to qpack.NewDecoder`. Adding the same `replace` line made the
  build succeed.
- **Verified:** yes (compiled).
- **Fix:** in Task 7 Step 3, copy the `replace` line into `engine/go.mod`. Add a note that every
  upstream bump must re-check the `replace` lines in mautrix-meta's `go.mod`.

### B2. Task 5 (line 162): the safety stop misses most of the ways Meta actually flags an account

The halt only watches `SendBridgeStatus` for `StateBadCredentials` or `StateUnknownError`. Upstream
reports account trouble through three other channels, and none of them produces a bridge state.

1. **At login.** `loginWithCookies` returns `loginerrors.Checkpoint`, `Challenge`, `Consent`,
   `TokenInvalidated` or `RateLimited` as an *error* from `SubmitCookies` (`M/pkg/connector/login.go:224-236`).
   It sends no bridge state. The native-login checkpoint at `login.go:564` works the same way.
   `loginerrors.HistoryPINLimit` comes back the same way from the PIN step
   (`login_history.go:172-173`).
2. **While sending.** A checkpoint, challenge, consent or suspended error hit while handling an
   outgoing message becomes a `MessageStatus` ("Facebook requires you to check your account…").
   It reaches only `SendMessageStatus`. See `M/pkg/connector/errors.go:32-37` and `errors.go:82-86`.
3. **While backfilling.** The same errors become a `RespError` of kind `LoginErrorKindUserAccount`
   (`errors.go:142-143`). They reach only the `ManualBackfill.DoneCallback` error.

So a checkpoint on the first login, on a send, or on a scroll-back would not halt. The owner could
then press Login again or keep sending. That breaks the spec rule "If Meta flags it, stop, do not
retry the login" (spec line 149).

- **Verified:** yes, by reading the source.
- **Fix:** have one `haltIfAccountError(err error)` helper that writes `DataDir/halted`. Call it from:
  - every login method's error path. Treat any `SubmitCookies` or `SubmitInput` error as halting,
    except a wrong PIN with attempts left. "PIN attempts exhausted" must halt too.
  - `SendMessageStatus`, when `errors.Is(status.InternalError, httpclient.ErrCheckpointRequired | ErrChallengeRequired | ErrConsentRequired | ErrAccountSuspended | ErrTokenInvalidated)`.
    The `httpclient` package is in `M/pkg/messagix/httpclient`.
  - the `LoadOlder` done callback, with the same check.

  Add fakenet tests for each channel: a login-time checkpoint error, a send-time checkpoint status
  and a backfill-time checkpoint error. Each must leave `Halted()` true across a reopen.

### B3. Tasks 6 and 9 (lines 179, 222): the user-agent premise is wrong, and the login step loses the fields the WebView needs

- **What is wrong:** the plan says the WebView's agent "reaches mautrix-meta … so the stored agent
  matches the WebView". It is only *stored*. The agent is saved into `UserLoginMetadata.LoginUA`
  (`M/pkg/connector/login.go:246-259`). Its only other use is copying it into bridge-state info
  (`client.go:835-836`). messagix always sends the fixed desktop agent from
  `M/pkg/messagix/useragent/useragent.go:7`:
  `Mozilla/5.0 (X11; Linux x86_64) … Chrome/<v>`.

  The login step also gives the client that agent to use
  (`facebookCookieStep`, `login.go:147-159`: `CookiesParams.UserAgent = useragent.UserAgent`).

  The plan's design therefore mints the session cookies in an Android WebView, whose agent contains
  `; wv)` and a mobile Chrome version. The same cookies are then used by a client that claims to be
  desktop Chrome on Linux. That is a fingerprint change inside a single session, on the one login
  the owner is allowed to make. It works against priority 1 (lowest flag risk).
- **The `Step` struct (Task 6, line 174) cannot express what the WebView needs:**
  - `CookiesParams.UserAgent`;
  - `CookiesParams.WaitForURLPattern`. Without it, the app does not know when login has finished.
    Its value is `^https://www\.facebook\.com/(?:messages/…)?…$` (`login.go:145`).
  - the cookie sources: each field has `Sources[{Type: cookie, Name: "xs"|"c_user"|"datr", CookieDomain: "facebook.com"}]`
    (`X/bridgev2/login.go:331-357`; `M/pkg/messagix/cookies/cookies.go:48`).

  `Field{ID, Name, Type, Options}` only fits user-input fields.
- **Verified:** yes, by reading the source. The flag-risk effect itself is a judgement (unverified).
- **Fix:**
  - Extend `Step` with `UserAgent`, `WaitForURLPattern` and `Cookies []{ID, Name, Domain}`.
  - In Task 9, call `webView.settings.userAgentString = step.userAgent` before loading the URL.
  - Read cookies only once the URL matches `WaitForURLPattern`.
  - Pass the same agent string on as `userAgent`. It then stays only as metadata, which is harmless.
  - Fix the plan text so nobody relies on `LoginUA` changing network behaviour.

---

## Important

### I1. Task 4 (lines 147, 152): `TestNothingFetchedWhenIdle` passes vacuously

- **What is wrong:** when bridgev2 creates a room, it writes the portal's backfill task with
  `NextDispatchMinTS = now + 1 min` (`BackfillMinBackoffAfterRoomCreate`, `X/bridgev2/portal.go:5976-5981`,
  `backfillqueue.go:23`). The queue only picks tasks with `next_dispatch_min_ts < now`
  (`X/bridgev2/database/backfillqueue.go:99`). A 12-second idle window therefore fetches nothing even
  with `MaxBatches: -1`, so the test can never fail. The real risks are not exercised at all:
  - tasks created with `BatchCount -1` by `EnsureExists` (`database/backfillqueue.go:44-46`);
  - tasks reset by mautrix-meta (`M/pkg/connector/history_cutover.go:14-33`).
- **Verified:** yes, by reading the source.
- **Fix:**
  - In the test, after the chats exist, push every task's `NextDispatchMinTS` into the past.
  - Also insert one task with `BatchCount -1`.
  - Run the queue (it polls every `BatchDelay`, here 5 s), then assert `FetchCount == 0`.
  - Do a mutation check: with `MaxBatches: -1` the test must fail.
  - Inject a short `BatchDelay` (for example 1 s) so the test does not take 12+ s.

### I2. Task 4 (line 147): `LoadOlder` can hang forever, and can race the queue

- **Missing task hangs:** if `GetNextForPortal` returns nil (no task yet, or a chat whose
  `ChatInfo.CanBackfill` is false), `ManualBackfill.Do` logs "No backfill task found". It does not
  call `DoneCallback`; it parks the callback on `portal.nextBackfillDoneCallback`
  (`X/bridgev2/backfillqueue.go:168-178`, `199-200`). A `LoadOlder` that waits on the callback blocks
  forever. The plan's text also dereferences the nil task.
- **Missing login ID:** `MarkDispatched` requires `user_login_id` to match
  (`database/backfillqueue.go:73-79`). A task with an empty `UserLoginID` fails to dispatch.
- **Race with the queue:** between `LoadOlder`'s `Upsert` and the manual task running, the queue
  loop can wake up on its timer (`backfillqueue.go:102-127`) and dispatch the same row. It converts
  `-1` to `msgCount/BatchSize` (`backfillqueue.go:348-358`), and the manual task then fetches
  nothing.
- **Exhausted history is refetched:** setting `IsDone=false` unconditionally makes every scroll at
  the top of an exhausted chat re-ask Meta.
- **Verified:** yes, by reading the source.
- **Fix:**
  - Create the task if it is nil, as `BackfillTask{PortalKey, UserLoginID: login.ID, BatchCount: -1}`.
  - Set `NextDispatchMinTS` to `database.BackfillNextDispatchNever` in the same `Upsert`, so the
    queue cannot pick it.
  - Skip the fetch if the task `IsDone`, and show "beginning of history".
  - Wait on the callback with a context timeout.
  - Rate-limit `LoadOlder`: one request in flight, and at least `BatchDelay` between requests
    across all chats. The manual path bypasses the queue's delay, because
    `WakeupBackfillQueue` signals `wakeupBackfillQueue` directly (`backfillqueue.go:42-48`).
  - Add tests for all of these.

### I3. Task 3 (line 132): the default command prefix routes every sent message to the command processor

- **What is wrong:** `QueueMatrixEvent` sends any `m.text` whose body starts with
  `Config.CommandPrefix` to `br.Commands` instead of the network (`X/bridgev2/queue.go:104-122`).
  `NewBridge` only fills in `"!bridge"` when the config is nil (`bridge.go:96-98`). The plan builds
  a config, so the prefix stays `""` and every message has the prefix. `TestSendReachesNetwork`
  would fail.
- **What the likely fix breaks:** the obvious repair is `"!bridge"` with `{"*": admin}`. Then any
  text the owner starts with `!bridge ` runs as an admin bridge command, for example logout or
  delete-portal.
- **Verified:** yes, by reading the source (and the config type-checks).
- **Fix:**
  - Set `CommandPrefix` to a value nobody can type, such as `"\x00um"`.
  - Grant `{"*": {SendEvents: true, Login: true}}` instead of admin. Commands stay off; nothing in
    milestone 1 needs admin.
  - Test that a message starting with `!` is sent normally.

### I4. Task 5 (line 162): stopping the bridge closes the shared database, so "stored chats stay readable" fails

- **What is wrong:** `Bridge.stop` ends with `br.DB.Close()` unless `ExternallyManagedDB` is set
  (`X/bridgev2/bridge.go:533-538`). The store shares that `*dbutil.Database`, so every read after a
  halt fails.
- **Deadlock risk:** calling `Stop` synchronously from inside `SendBridgeStatus` runs on the
  per-login state-queue goroutine, while `stop` destroys that same queue (`bridge.go:513-523`,
  `bridgestate.go:83-96`).
- **No test:** the Task 5 tests do not check readability after a halt.
- **Verified:** yes, by reading the source.
- **Fix:**
  - Set `br.ExternallyManagedDB = true`. Call `br.DB.Upgrade(ctx)` yourself before `Start`, because
    `StartConnectors` skips it when the flag is set (`bridge.go:188-193`).
  - Do the halt in a new goroutine: write the file first, then call `br.Stop()`.
  - `Resume` must build a fresh `Bridge`.
  - Add the test: halt, then `Chats()` still returns rows.

### I5. Tasks 2 and 6 (lines 98, 179): `SetSelf` is called too late and is not persisted

- **Called too late:** the cookie login creates the `UserLogin` and starts connecting *before*
  returning the history steps (`M/pkg/connector/login.go:250-276`, then `startHistory`). Messages
  that arrive during the PIN step get `FromMe=false`.
- **Not persisted:** `SetSelf` is in-memory only. After any restart, all of the owner's own new
  messages show as incoming.
- **Verified:** yes, by reading the source.
- **Fix:** implement `NewUserIntent(ctx, "@me:local", token)` and return an intent whose MXID is the
  user. Then `User.DoublePuppet` (`X/bridgev2/user.go:137-160`) returns it for every
  `IsFromMe` event (`portal.go:2928-2933`), and `FromMe` is simply `intent == me`. Drop `SetSelf`.
  Keep `TestFromMe`, but run it through bridgev2 with an `IsFromMe` remote event, across a reopen.

### I6. Spec gap (spec line 120): "Opening a chat marks it read" is not in the plan

- **What is wrong:** Task 2 makes read calls no-ops, which only covers the network-to-local
  direction. No task sends read receipts to Meta. The spec lists "reading without sending seen" as
  *dropped*. A client that replies but never marks chats read behaves unlike an official client.
  That hurts the two-week flag test (unverified effect).
- **Fix:** add `MarkRead(chatID)` to the engine and the binding, and send an `m.receipt` through
  `QueueMatrixEvent` when a thread opens. Test it with a fakenet that records receipts
  (implement `ReadReceiptHandlingNetworkAPI`).

### I7. Global constraint (line 22): "Never log … message text" has no mechanism and no test

- **What is wrong:** upstream logs payloads at debug and trace. Examples:
  - `M/pkg/messagix/syncManager.go:158` (`RawJSON("payload")`);
  - `socket.go:141`;
  - `e2ee-register.go:80`;
  - `X/bridgev2/portal.go:4997` (`Any("content", …)`).

  gomobile sends Go stderr to logcat, which `adb` can read, and so can root apps on this Magisk
  phone. The Task 6 log test runs with the fakenet, so it never sees upstream logging.
- **Verified:** partly. The source was read; the Info-level output of a live session was not
  inspected (unverified).
- **Fix:**
  - Pin the zerolog level to `Info` in `core.Open`, with no override from config, and set the
    global level too.
  - Write logs only to a size-capped file in app-private storage, or to logcat at Warn.
  - Add a test that drives one send and one receive through the engine with the level forced to
    Info, then greps the output for the body text.

### I8. Known gap (line 26): deferring database encryption causes real exposure and rework that the plan does not account for

- **What is stored in plaintext.** The same SQLite file will hold:
  - the Facebook session cookies (`xs`, `c_user`, `datr`) in `user_login.metadata`;
  - the whatsmeow/Signal identity and session keys for encrypted chats (whatsmeow `sqlstore` tables,
    `M/pkg/connector/connector.go:39-43`);
  - the secure-history device and epoch keys derived from the PIN
    (`LoginMeta.HistoryDevice`, `login_history.go:246-253`);
  - every loaded message.
- **What the plan relies on does not hold:**
  - The phone runs Magisk, so any root-granted app can read `/data/data`.
  - `allowBackup="false"` does not stop device-to-device migration for apps targeting API 31+.
    `android:dataExtractionRules` is also needed (Android docs; not tested here).
  - The account is already suspected compromised, which makes leaked cookies worse.
  - The WebView keeps a **second plaintext copy** of the session in `app_webview/…/Cookies`.
- **Why deferring costs rework:** encryption at rest later means a SQLCipher-capable driver
  (`mattn/go-sqlite3` has none), a plaintext-to-encrypted migration (`sqlcipher_export`) and
  leftover plaintext on flash that cannot be reliably erased. Real data is written in Task 10, and
  the milestone needs two further weeks of use, so the "next plan" would migrate weeks of real data.
- **Fix (one of):**
  - (a) Move encryption into this plan before Task 10. Use a Keystore-wrapped key, as already done in
    `~/proton-mail-client` (SessionCipher), and a SQLCipher driver registered under a name starting
    `sqlite`. dbutil maps any `sqlite*` driver name to the SQLite dialect
    (`go.mau.fi/util/dbutil/database.go:39-46`).
  - (b) Get the owner to accept these specific exposures in writing.

  In either case:
  - add `dataExtractionRules` that exclude everything;
  - call `CookieManager.removeAllCookies` and `WebStorage.deleteAllData` right after `SubmitCookies`;
  - in Task 10, record that the phone's Magisk root grants were reviewed.

### I9. Task 8 (line 213): the `gomobile bind` command fails as written

- **What fails:**
  1. gobind is not on PATH. The command prints
     `gomobile: gobind was not found. Please run gomobile init before trying again`.
  2. Once that is fixed, it fails again with `gomobile: missing golang.org/x/mobile dependency`.
- **Verified:** yes, both reproduced on a minimal module.
- **Fix:** in `build-aar.sh`, copy `~/proton-mail-client/engine/build-aar.sh`:
  - `export PATH="$PATH:$HOME/go/bin"`;
  - `go get -tool golang.org/x/mobile/cmd/gobind` in `engine/` (proton's `go.mod` has the same
    `tool` line);
  - build `-target=android/arm64,android/amd64`. The emulator is x86_64; see I10.

  With PATH fixed and the dependency present, bind succeeded with both JDK 21 and JDK 27.

### I10. Task 9 (lines 224, 226): the instrumented test cannot run on this machine as planned

- **What is wrong:**
  - No emulator binary, system image or AVD exists.
  - An `android/arm64`-only AAR will not load on an x86_64 emulator. Any class that touches the Go
    library would fail with `UnsatisfiedLinkError`.
  - `open(...)` taking a fakenet (Task 8) is unexported, so Kotlin cannot reach it. The
    "debug-only fake session" must be a Kotlin fake behind an interface. This is unstated, and
    "the release build contains no fake session" depends on it.
- **Verified:** yes for the missing emulator and system images, by searching the SDK and home
  directories.
- **Fix:**
  - Add a setup step: install `emulator` and a `system-images;android-37;…;x86_64` image with the
    `android` CLI that proton's HANDOFF mentions, using `--no-metrics`. No sudo is needed, and
    `/dev/kvm` is already accessible.
  - Build amd64 into the debug AAR.
  - Define a Kotlin `EngineApi` interface, with the real implementation wrapping `mobile.Session`
    and the fake in `src/debug`.
  - Make sure the instrumented test never opens the login WebView, which would load facebook.com
    from the emulator.
  - Set `JAVA_HOME=/usr/lib/jvm/java-21-openjdk` for Gradle, as proton does. JDK 27 is the default
    and untested with this Gradle/AGP.

### I11. Task 9 (line 220): the foreground-service type is unspecified, and the obvious choice is time-limited

- **What is wrong:** API 34+ requires a type. `dataSync` is capped at 6 hours per 24 hours on
  Android 15+. Then the system stops the service and the app reconnects (a full page load). That is
  churn during the two-week quiet period.
- **Verified:** no; this is Android platform behaviour from the docs, not tested on /e/OS.
- **Fix:** use `specialUse`, with `FOREGROUND_SERVICE_SPECIAL_USE` and the
  `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` property. Name this in the plan.

### I12. Tasks 6 and 10 (lines 181, 234): killing the app during the PIN step forces a second login

- **What is wrong:** the history-restore flow lives only inside the in-memory `LoginProcess`. The
  only way in is `startHistory`, which runs after `SubmitCookies` (`login.go:318-323`). There is
  no command or other entry point; `M/pkg/connector/commands.go` only has `toggle-encryption`. If
  Android kills the process between the cookie step and the PIN step, the login is saved and
  connects, but encrypted history can only be added by logging in again. Task 10 allows one login.
- **Also:** the PIN field is `Optional: true` (`login_history.go:62`). Submitting it empty finishes
  login *without* history (`login_history.go:152-153`).
- **Verified:** yes, by reading the source.
- **Fix:**
  - Keep the `LoginProcess` in the foreground service, never in an activity.
  - Make the PIN form require exactly 6 digits before submitting.
  - In the Task 10 steps, tell the owner not to leave the app between the cookie step and the PIN
    step.
  - Add an engine test: the process restarts after cookies, and the engine reports "logged in,
    history not set up" rather than silently showing a partial history.

---

## Minor

1. **Task 1 (line 85): driver not registered.** `"sqlite3-fk-wal"` is registered only by
   `go.mau.fi/util/dbutil/litestream` (`register.go:55`). Neither bridgev2 nor mautrix-meta imports
   it; `go list -deps` shows neither litestream nor `mattn/go-sqlite3` in the graph. Without
   `import _ "go.mau.fi/util/dbutil/litestream"`, Open fails with `sql: unknown driver`. Verified.
2. **Task 1: store details.**
   - `UpsertMessage` must insert the chat row if it is missing; `TestOlderMessageKeepsPreview`
     relies on this and the interface does not say it.
   - `UpsertChat` must not blank out the preview or activity.
   - Several test calls drop errors (`got, _ :=`, unchecked `UpsertMessage`).
   - Give um_ tables their own version table with `db.Child("um_version", upgrades, log)`.
     `database.New` replaces `db.UpgradeTable` on the shared handle (`X/bridgev2/database/database.go:73`),
     just as mautrix-meta uses `Child("meta_version")` (`M/pkg/metadb/database.go:53`).
   - Add `network` and `account_id` columns now; the spec needs several identities per person from
     milestone 2 (spec line 154).
3. **Task 1, statuses.** Add `"unknown"` for sends with `IsCertain=false`. mautrix-meta marks
   timeouts uncertain (`errors.go`, the "no response from Facebook" case), and showing them as
   "failed" invites a manual resend that could duplicate the message. On `Open`, turn rows left
   `"pending"` by a crash into `"unknown"`.
4. **Task 3: hidden dependency on Task 6.** Remote events need a `UserLogin`, so the fakenet in
   Task 3 must create one directly (`user.NewLogin`) until Task 6 adds the login flow. Say so.
5. **Task 4: endless queue re-dispatch.** With `MaxBatches: 0`, tasks are never marked done
   (`backfillqueue.go:396-400`), so the queue re-dispatches every task about every 5 s forever.
   There is no network traffic, but there is constant DB and CPU wake-up on the phone. Accept it
   and say so, or raise `BatchDelay` when idle.
6. **Task 4 note (line 149): only partly correct.** After the PIN, `queueEncryptedBackfill`
   (`M/pkg/connector/history.go:65-91`) queues manual tasks for every encrypted chat. A page is
   fetched only where the task's `BatchCount` is `-1`. Tasks already created at room creation have
   `0` and fetch nothing. The real number of fetches depends on that ordering. Test it, or describe
   it as "up to one page per encrypted chat".
7. **Task 7, config:**
   - `thread_backfill.batch_count: -1` is already the default (`example-config.yaml:45`), so that
     assertion is weak. Only `e2ee_backfill` (default `false`, line 36) and `batch_delay`
     (default `2s`) change.
   - `-1` also means that on first connect every thread page is fetched, 5 s apart. That is a
     one-time burst; ask the owner to accept it explicitly.
   - Consider `cache_connection_state: true`. Android restarts processes often, and each cold start
     without cached state is a full reconnect (`client.go:225-241`). The flag effect is unverified.
8. **Task 7, offline test.** Replacing `http.DefaultTransport` proves nothing: messagix and mediadl
   build their own clients (`connector.go:83-92`). Make `unshare -rn` the main check, not the
   fallback. Build the test binary first (`go test -c`), because `go` cannot reach the module proxy
   inside the namespace. Static reading shows that `Start` with no logins makes no network calls.
9. **Task 8, binding code.**
   - A method parameter named `json` (line 205) shadows `encoding/json` inside that method.
   - `LoginStep.Instructions` and `LoginInputDataField.Name` are `l10n.Message`, not strings
     (`X/bridgev2/login.go:219,445`); use `.Text` or render them.
10. **Task 1 (line 52): repository hygiene.**
    - Add `android/app/libs/*.aar` (tens of MB), `build/`, `local.properties`, `*.db*` and
      `.gradle/` to `.gitignore` before the Task 8 commit.
    - Commit the spec, plan and this review in the first commit.
    - The spec's mockups sit under the git-ignored `.superpowers/`; copy them into `docs/` if they
      should be kept.
11. **Line 23: pin note.** "v26.11 is untagged" is wrong. `v0.2611.0` *is* the v26.11 module tag:
    the proxy shows it dated 2026-11-16, its `cmd/mautrix-meta/main.go` says `Version: "26.11"`, and
    its CHANGELOG head matches da2e1c8. Keep the da2e1c8 pin if v0.2611.0 really breaks encrypted
    chats, but that claim is unverified here. This also answers the spec's "Unverified" item.
12. **Licences.**
    - mautrix-meta is AGPL-3.0, and `LICENSE.exceptions` covers only Beeper and Element.
    - `go.mau.fi/libsignal` is GPL-3.0; mautrix-go and whatsmeow are MPL-2.0.
    - Personal use triggers no obligations. Installing the APK on anyone else's phone (or publishing
      the repo) makes the whole app AGPL, with a duty to offer source.
    - Add `LICENSE` (AGPL-3.0-or-later) in Task 1.
13. **Task 9 (line 222): offline guard for Tasks 1-9.** Add a debug-build `WebViewClient` that
    refuses `*.facebook.com` unless a "live" flag is set. That keeps Tasks 1-9 offline even if
    someone opens the login screen while testing.
14. **Task 3 (line 132): config defaults.** `BridgeConfig` built by hand leaves every other field
    zero. That is fine as checked:
    - `PortalEventBuffer 0` means events are handled synchronously (`portal.go:369-373`), which makes
      the tests deterministic;
    - `BridgeStatusNotices ""` sends no notices, so no management room is created;
    - `UnknownErrorAutoReconnect 0` disables auto-reconnect, since values under 1 min are ignored
      (`bridgestate.go:272-276`).

    Write these choices down so nobody "fixes" them later.

---

## Offline check (Tasks 1-9)

Confirmed by reading the source, not by running it.

- **No contact with Meta without a `UserLogin`.** `Bridge.Start` → `StartLogins` only connects
  existing logins (`bridge.go:428-447`). `MetaConnector.Start` only upgrades the database and sets
  up HTTP clients (`connector.go:51-63`). The fakenet tests never load mautrix-meta's client.
- **Network traffic in Tasks 1-9 comes only from tooling:**
  - the Go module proxy;
  - Gradle and Google Maven;
  - emulator and system-image downloads, if I10 is followed.
- **Residual risks:**
  - a WebView opened by hand during Task 9 testing would load facebook.com (Minor 13);
  - a builder "just trying" Task 10 early, which the plan already forbids.
- **One correction:** Task 7's own test does not prove offline behaviour (Minor 8).

## Tests: summary of the weak ones

- `TestNothingFetchedWhenIdle`: vacuous (I1).
- Task 5 tests: do not cover the halt channels that matter (B2) or readability after a halt (I4).
- Task 6 log test: sees only engine logs, not upstream ones (I7).
- `TestFromMe`: uses an in-memory self ID that a restart loses (I5).
- Task 7 transport test: vacuous (Minor 8).
- The Task 1-3 tests are reasonable once the Minor items are fixed.

## Verdict

**Build after the listed fixes.** The architecture holds up against the real source:
- `NewBridge` with a custom `MatrixConnector` and `BotIntent`, and `commands.NewProcessor` for
  Meta's `Init`;
- the manual backfill mechanism, the step IDs and the cookie flow;
- the `android/arm64` cross-compile.

All of it type-checks or builds. No re-plan is needed. Fix B1-B3 in the plan text before Task 1 starts:
- B1 is one line in Task 7;
- B2 changes Tasks 5 and 6;
- B3 changes Tasks 6 and 9.

Fold I1-I12 into the tasks they name. The owner should explicitly decide I8 (encryption before
Task 10, or accepting the listed exposures) and Minor 7 (the first-connect thread burst).
