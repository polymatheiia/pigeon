# Messenger Proof Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Milestone 1 of the spec: from the owner's phone, log in to Messenger, list conversations, load encrypted history with the PIN, send and receive text.

**Architecture:** A Go engine embeds the mautrix bridge framework (`bridgev2`) and replaces its Matrix side with a local encrypted SQLite store, so `mautrix-meta` runs unchanged with no server. `gomobile` exposes the engine to a minimal Android app. Everything is built and tested against a fake network; the real account is touched only in the last task.

**Tech Stack:** Go 1.27 (module `go 1.26`), `go.mau.fi/mautrix-meta`, `maunium.net/go/mautrix/bridgev2`, `github.com/ncruces/go-sqlite3 v0.39.0` with its `adiantum` encrypting VFS, gomobile, NDK 30.0.16248370, Kotlin, Android platform 37.

**Spec:** `docs/superpowers/specs/2026-12-13-unified-messenger-design.md`
**Review:** `docs/superpowers/reviews/2026-12-13-messenger-proof-review.md` (folded into this version).

Later milestones (inbox with Telegram, other networks, new features, laptop, calls) get their own plans.

## Global Constraints

- Lowest flag risk comes first. No automated test may contact Meta. Tasks 1-9 are offline apart from downloading tools and modules.
- "If Meta flags it, stop, do not retry the login, and decide with the owner how to go on."
- The app sends no message on its own. Old history loads only when the owner opens or scrolls a chat. Opening a chat marks it read.
- The message database and logins are encrypted on the phone (spec, agreed).
- No accounts are created for testing. No analytics.
- Phone: Galaxy M31, /e/OS (Android 16). The app must not require root.
- Never log the PIN, cookies, message text, the database key or the database URI (it contains the key).
- No `sudo` in any step. If something needs it, stop and ask the owner.
- Pins: `go.mau.fi/mautrix-meta v0.2611.1-0.20261211142633-da2e1c8ec0a3` (commit `da2e1c8`; chosen over tag `v0.2611.0`, which is v26.11 and is reported to have broken encrypted chats (not verified)); `maunium.net/go/mautrix v0.33.1-0.20261202125714-450fe6fead9e`.
- `engine/go.mod` must repeat mautrix-meta's `replace` line, or the build fails (`undefined: quic.ConnectionTracingID`):
  `replace github.com/imroc/req/v3 => github.com/beeper/req/v3 v3.0.0-20261112020631-42bebc180e13`
  On every upstream bump, re-read the `replace` lines in mautrix-meta's `go.mod`.
- Never import `mattn/go-sqlite3` or `go.mau.fi/util/dbutil/litestream`: mattn registers the same `sqlite3` driver name as ncruces and the program panics at start.
- Licences: mautrix-meta is AGPL-3.0, libsignal GPL-3.0. Personal use only. Giving the APK to anyone triggers the source obligations.
- Read the pinned sources under `$(go env GOMODCACHE)` when a signature is needed. Do not guess it.
- Go test snippets use `require`; never drop an error in a test.

**Accepted by the owner (2026-12-13):** the first connect fetches every conversation page, 5 s apart.

## Review Focus

- A warning or checkpoint arrives at login, on send, while loading history or mid-session: everything stops, and stays stopped after a restart (Tasks 5, 6).
- The app is killed and reopened: no duplicate messages, no new login, no burst of history fetches, own messages still shown as own (Tasks 3, 4).
- A wrong PIN: the remaining attempts are shown and nothing retries by itself (Task 6).
- A send fails or times out: the message shows as failed or unknown and is not resent (Task 3).
- The network redelivers a message: one row, not two (Tasks 1, 2).
- No message text or secret is readable on disk or in logs (Tasks 1, 3, 8, 9).

## File Structure

```
engine/go.mod            module unifiedmessenger/engine
engine/store/            encrypted database, chats and messages tables
engine/localmatrix/      bridgev2 Matrix connector writing to store
engine/core/             engine wiring, config, logging, login, halt, history
engine/fakenet/          scripted NetworkConnector for tests
engine/mobile/           gomobile API (strings, JSON and the key bytes only)
android/                 minimal proof app
```

---

### Task 1: Encrypted store

**Files:** Create `.gitignore` additions, `LICENSE`, `engine/go.mod`, `engine/store/db.go`, `engine/store/store.go`, `engine/store/store_test.go`; run `git init` in the project root.

**Interfaces (produces):**
```go
func OpenDB(path string, key []byte) (*dbutil.Database, error)      // len(key) must be 32
type Chat struct { ID, Name, Preview, Network, AccountID string; IsGroup bool; LastActivityMS int64 }
type Message struct { ID, ChatID, SenderID, SenderName, Body, Status string; TimestampMS int64; FromMe bool }
func Open(ctx context.Context, db *dbutil.Database) (*Store, error)  // tables prefixed um_
func (s *Store) UpsertChat(ctx, Chat) error                          // never blanks preview or activity
func (s *Store) Chats(ctx) ([]Chat, error)                           // newest first
func (s *Store) UpsertMessage(ctx, Message) error                    // creates the chat row if missing; updates preview and activity only if newer
func (s *Store) DeleteMessage(ctx, id string) error
func (s *Store) Messages(ctx, chatID string, beforeMS int64, limit int) ([]Message, error) // oldest first
func (s *Store) SetStatus(ctx, messageID, status string) error       // "", "pending", "sent", "failed", "unknown"
```
`Open` turns rows left `"pending"` by a crash into `"unknown"`. The um_ tables have their own version table (`db.Child("um_version", upgrades, log)`), because `bridgev2` replaces the upgrade table on the shared handle.

`OpenDB` uses `dbutil.NewWithDialect(uri, "sqlite3")` with blank imports of `github.com/ncruces/go-sqlite3/driver` and `.../vfs/adiantum`. Build `uri` with `net/url`:
```
file:<path>?vfs=adiantum&hexkey=<64 hex>&_txlock=immediate&_pragma=busy_timeout(10000)&_pragma=journal_mode(wal)&_pragma=foreign_keys(on)&_pragma=temp_store(memory)
```
A spike on 2026-12-13 confirmed this: the bridgev2, mautrix-meta and whatsmeow schema upgrades run, neither the database nor the `-wal` file shows plaintext, a wrong key fails, and it builds for `android/arm64`. Android runtime behaviour (shared-memory WAL) is checked in Task 9.

- [ ] **Step 1:** `git init`. Add to `.gitignore`: `android/app/libs/*.aar`, `build/`, `local.properties`, `*.db*`, `.gradle/`, `*.jks`. Add `LICENSE` (AGPL-3.0-or-later). Copy the mockups from `.superpowers/brainstorm/*/content/` to `docs/mockups/`. Commit these with the spec, plan and review: `docs: spec, plan and review`.
- [ ] **Step 2: Write failing tests**
```go
func TestRedeliveryMakesOneRow(t *testing.T) {
	s := open(t)
	m := Message{ID: "m1", ChatID: "c1", Body: "hi", TimestampMS: 100}
	require.NoError(t, s.UpsertMessage(ctx, m))
	require.NoError(t, s.UpsertMessage(ctx, m))
	got, err := s.Messages(ctx, "c1", math.MaxInt64, 10)
	require.NoError(t, err)
	require.Len(t, got, 1)
}
func TestOlderMessageKeepsPreview(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertMessage(ctx, Message{ID: "new", ChatID: "c1", Body: "new", TimestampMS: 200}))
	require.NoError(t, s.UpsertMessage(ctx, Message{ID: "old", ChatID: "c1", Body: "old", TimestampMS: 100}))
	chats, err := s.Chats(ctx)
	require.NoError(t, err)
	require.Equal(t, "new", chats[0].Preview)
	require.EqualValues(t, 200, chats[0].LastActivityMS)
}
```
  Also: `TestUpsertChatKeepsPreview`; `TestPendingBecomesUnknownOnOpen`; `TestKeyLength` (31 bytes errors); `TestWrongKeyFails`; `TestNoPlaintextOnDisk` (write a marker body; before closing, neither the database nor `-wal` contains it, and the database does not start with `SQLite format`).
- [ ] **Step 3:** `cd engine && go test ./store/` fails (undefined).
- [ ] **Step 4:** Implement.
- [ ] **Step 5:** `go test ./store/` passes.
- [ ] **Step 6:** Commit `feat: encrypted message store`.

### Task 2: Local Matrix connector

**Files:** Create `engine/localmatrix/connector.go`, `intent.go`, `connector_test.go`.

**Interfaces:**
- Consumes: `store.Store`.
- Produces:
```go
type Event struct { Type, ChatID, MessageID, Status, Detail string } // Type: chat|message|send_status|state
func New(st *store.Store, me id.UserID, sink func(Event)) *Connector
```
`*Connector` implements `bridgev2.MatrixConnector` plus `BotIntent()` (required by `NewBridge`); its intent type implements `bridgev2.MatrixAPI`.

Own messages: `NewUserIntent(ctx, me, token)` returns an intent whose MXID is `me`. `User.DoublePuppet` then returns it for every `IsFromMe` remote event, so `FromMe` is simply `intent MXID == me`. There is no in-memory self ID.

Rules: `GetCapabilities` returns `BatchSending: true`. Room and event IDs are deterministic from portal key and (message ID, part ID), so redelivery overwrites. `SendMessage` with an `m.replace` relation edits the target; a redaction deletes it. `BatchSend` stores every event. `CreateRoom`, `SendState`, `GetMembers`, `GetMemberInfo` and `GetPowerLevels` keep consistent room state (persisted). Read and typing calls coming from the network do nothing. `UploadMedia` stores nothing and returns a placeholder URI (milestone 1 is text only, and nothing may land on disk in plaintext). `SendMessageStatus` sets "sent" on success, "failed" when `IsCertain`, otherwise "unknown". `SendBridgeStatus` emits `Event{Type: "state", Status: <StateEvent>, Detail: <Error>}`.

- [ ] **Step 1: Write failing tests** with these names and assertions:
  - `TestInterfaces`: `var _ bridgev2.MatrixConnector = (*Connector)(nil)` and `var _ bridgev2.MatrixAPI = (*intent)(nil)`.
  - `TestSendEditRedact`: send text "a", edit to "b" → one message with body "b"; redact → none.
  - `TestBatchSendTwiceStoresOnce`: the same two-event batch twice → two messages.
  - `TestFromMe`: a message sent with the `NewUserIntent` intent has `FromMe == true`; one from `GhostIntent("42")` has `false`.
  - `TestRoomStateSurvivesReopen`: members set via `CreateRoom` are returned by a new connector on the same database.
- [ ] **Step 2:** `go test ./localmatrix/` fails.
- [ ] **Step 3:** Implement. `bridgev2/matrixinterface.go` is the contract.
- [ ] **Step 4:** Tests pass. **Step 5:** Commit `feat: local matrix connector`.

### Task 3: Engine wiring with a fake network

**Files:** Create `engine/fakenet/fakenet.go`, `engine/core/engine.go`, `engine/core/logging.go`, `engine/core/engine_test.go`.

**Interfaces:**
- Consumes: Tasks 1, 2.
- Produces:
```go
type Config struct { DataDir string; Key []byte; Network bridgev2.NetworkConnector; Sink func(localmatrix.Event) }
func Open(ctx context.Context, cfg Config) (*Engine, error)
func (e *Engine) Chats(ctx) ([]store.Chat, error)
func (e *Engine) Messages(ctx, chatID string, beforeMS int64) ([]store.Message, error)
func (e *Engine) Send(ctx, chatID, text string) (messageID string, err error)
func (e *Engine) MarkRead(ctx, chatID string) error
func (e *Engine) Close()
```
`fakenet.New()` returns a connector with `Deliver(chatID, msgID, senderID, text string)`, `DeliverOwn(chatID, msgID, text string)` (an `IsFromMe` event), `FailSends(bool)`, `TimeoutSends(bool)` (returns a `MessageStatus` with `IsCertain: false`), `SetState(status.BridgeState)`, `Sent() []string`, `ReadReceipts() []string` (it implements `ReadReceiptHandlingNetworkAPI`), `FetchCount(chatID string) int`, and `AddLogin()` (creates a `UserLogin` directly with `user.NewLogin`; remote events need one before Task 6 exists).

Wiring: `bridgev2.NewBridge("um", db, log, cfg, localmatrix, network, commands.NewProcessor)` — the Meta connector's `Init` requires `*commands.Processor`. User `@me:local`.

`BridgeConfig` choices, each deliberate:
- `CommandPrefix: "\x00um"`. An empty prefix routes every sent message to the command processor, and `!bridge` would let typed text run commands.
- Permissions `{"*": {SendEvents: true, Login: true}}`. No admin, no commands.
- `PortalEventBuffer: 0` (events handled synchronously), `BridgeStatusNotices: ""`, `UnknownErrorAutoReconnect: 0`.

Database: the engine owns it. Set `br.ExternallyManagedDB = true` (otherwise stopping the bridge closes it) and call `br.DB.Upgrade(ctx)` yourself before `Start`, which skips it when the flag is set. `Engine.Close` closes the database.

`Send` stores the message as "pending", then calls `QueueMatrixEvent` with an `m.text` event; the status callback settles it. `MarkRead` queues an `m.receipt` (`EphemeralEventReceipt`) for the newest message not from me, in the shape `portal.handleMatrixReceipts` reads.

Logging (`logging.go`): zerolog fixed at Info, with no override from config, set globally too (`zerolog.SetGlobalLevel`, and point `zerolog/log.Logger` and the standard `log` package at the same writer). Write to `DataDir/engine.log`, capped at 1 MB with one rotation. Nothing goes to stderr, which gomobile sends to logcat.

- [ ] **Step 1: Write failing tests:**
  - `TestIncomingAppears`: `Deliver("c1","m1","bob","hi")` → eventually one chat with preview "hi".
  - `TestSendReachesNetwork`: `Send` "yo" → `Sent()` is `["yo"]`, status "sent".
  - `TestBangTextIsSentNotRun`: `Send` "!bridge logout" → `Sent()` has that exact text and the login still exists.
  - `TestFailedSendNotRetried`: `FailSends(true)`, `Send` → status "failed"; then `FailSends(false)`, `Close`, reopen → `Sent()` still empty.
  - `TestUncertainSendShowsUnknown`: `TimeoutSends(true)`, `Send` → status "unknown".
  - `TestRestartKeepsOneCopy`: deliver, close, reopen, redeliver `m1` → one message.
  - `TestOwnMessageStaysOwnAfterReopen`: reopen, `DeliverOwn` → `FromMe == true`.
  - `TestMarkReadSendsReceipt`: deliver, `MarkRead` → `ReadReceipts()` has that message.
  - `TestLogsCarryNoMessageText`: send and receive a unique marker → `engine.log` does not contain it.
- [ ] **Step 2:** `go test ./core/` fails. **Step 3:** Implement. **Step 4:** Passes. **Step 5:** Commit `feat: engine wiring`.

### Task 4: History only on demand

**Files:** Create `engine/core/history.go`, `engine/core/history_test.go`.

**Interfaces:** Produces `func (e *Engine) LoadOlder(ctx context.Context, chatID string) (atStart bool, err error)` (one page per call).

Backfill config: `Enabled: true`, `MaxInitialMessages: 0`, `MaxCatchupMessages: 50`, `Queue: {Enabled: true, Manual: true, BatchSize: 30, BatchDelay: <injectable, 5 by default>, MaxBatches: 0}`. With `MaxBatches: 0` the queue fetches nothing for a task whose `BatchCount` is 0 or more. A manual fetch with `BatchCount -1` fetches exactly one page (`mautrix-meta` does not override the limit).

`LoadOlder`:
1. Read the portal's task: `DB.BackfillTask.GetNextForPortal(ctx, key, true)`. If nil, create `BackfillTask{PortalKey: key, UserLoginID: login.ID}` — a missing task would otherwise park the callback forever. If `UserLoginID` is empty, set it (`MarkDispatched` matches on it).
2. If `IsDone`, return `atStart = true` without calling the network.
3. Set `BatchCount = -1` and `NextDispatchMinTS = database.BackfillNextDispatchNever` in one `Upsert`, so the queue cannot take the row first.
4. `WakeupBackfillQueue(&bridgev2.ManualBackfill{Source, Portal, DoneCallback})` and wait for the callback with a 60 s context timeout.

One request in flight at a time, and at least `BatchDelay` between requests across all chats (the manual path bypasses the queue's delay). Verify all of this against `backfillqueue.go` while writing the tests.

Notes: after the PIN step, `mautrix-meta` queues encrypted chats, and fetches up to one page per encrypted chat, paced. With `MaxBatches: 0` the batch limit never marks a task done, so the queue re-dispatches them every `BatchDelay` with no network traffic; accepted for this milestone.

- [ ] **Step 1: Write failing tests** (inject `BatchDelay` 1 s):
  - `TestNothingFetchedWhenIdle`: create three chats; set every task's `NextDispatchMinTS` into the past and give one of them `BatchCount -1` (new tasks otherwise wait a minute and the test proves nothing); run 3 s → every `FetchCount` is 0. Mutation check: with `MaxBatches: -1` this test must fail.
  - `TestLoadOlderFetchesOnePage`: `LoadOlder("c1")` → `FetchCount("c1") == 1`, others 0; a second call → 2, with older messages added.
  - `TestLoadOlderWithoutTask`: delete the task first → still returns, one fetch.
  - `TestLoadOlderStopsAtStart`: after the fake reports no more history, the next call returns `atStart` and `FetchCount` does not rise.
  - `TestLoadOlderIsPaced`: two chats called together → the fetches are at least `BatchDelay` apart.
- [ ] **Step 2:** Fail. **Step 3:** Implement. **Step 4:** Pass. **Step 5:** Commit `feat: history on demand`.

### Task 5: Safety stop

**Files:** Create `engine/core/halt.go`, `halt_test.go`; modify `engine.go`, `history.go`, `fakenet`; add the mautrix-meta pin and the `replace` line to `engine/go.mod`.

**Interfaces:** Produces `func (e *Engine) Halted() (bool, string)`, `func (e *Engine) Resume(confirm string) error` (requires `confirm == "I checked the account"`) and the internal `haltIfAccountError(err error)`.

Meta reports trouble through several channels. All of them halt:
1. **Bridge state** `StateBadCredentials` or `StateUnknownError`.
2. **Send status:** `errors.Is(status.InternalError, …)` for `httpclient.ErrCheckpointRequired`, `ErrChallengeRequired`, `ErrConsentRequired`, `ErrAccountSuspended`, `ErrTokenInvalidated`, `ErrRateLimited`, or `whatsmeow.ErrIQRateOverLimit`. `httpclient` is `go.mau.fi/mautrix-meta/pkg/messagix/httpclient`.
3. **History:** the same check on the `LoadOlder` callback error.
4. **Login:** Task 6.

Halting writes `DataDir/halted` (a short code, synced to disk) first, then sets the in-memory flag, emits `state` with status "halted", and calls `br.Stop()` **in a new goroutine** (calling it from inside a status callback can deadlock). While the file exists, `Open` upgrades the database but does not start the bridge, and `Send`, `MarkRead`, `LoadOlder` and login methods return `ErrHalted`. Stored chats stay readable. `Resume` removes the file and builds a fresh `Bridge`. `StateTransientDisconnect` does not halt.

- [ ] **Step 1: Write failing tests:**
  - both halting states: `Halted()` is true with the code, `Send` returns `ErrHalted`; after reopen the fake's connect count is 0;
  - a send failing with a checkpoint error, and one with a rate limit: halted, still halted after reopen;
  - a history fetch failing with a checkpoint error: same;
  - after a halt, `Chats()` and `Messages()` still return the stored rows;
  - an ordinary send failure and a transient disconnect do not halt;
  - `Resume("yes")` errors; `Resume("I checked the account")` clears it.
- [ ] **Step 2:** Fail. **Step 3:** Implement. **Step 4:** Pass. **Step 5:** Commit `feat: stop on account warnings`.

### Task 6: Login steps

**Files:** Create `engine/core/login.go`, `login_test.go`; extend `fakenet`.

**Interfaces:**
```go
type Cookie struct { ID, Name, Domain string; Required bool }
type Field struct { ID, Name, Type, Pattern string; Options []string }
type Step struct {
	Type, ID, Instructions string          // Type: cookies|user_input|complete
	URL, UserAgent, WaitForURLPattern string // cookies steps
	Cookies []Cookie
	Fields  []Field                          // user_input steps
}
func (e *Engine) StartLogin(ctx, flowID string) (Step, error)
func (e *Engine) SubmitCookies(ctx, cookies map[string]string, userAgent string) (Step, error)
func (e *Engine) SubmitInput(ctx, input map[string]string) (Step, error)
func (e *Engine) HistorySetUp(ctx) (bool, error)
```
Uses `bridgev2.LoginProcessCookies` and `LoginProcessUserInput`. Cookie steps copy `CookiesParams` (URL, `UserAgent`, `WaitForURLPattern`, and each field's cookie source name and domain). `Instructions` and field names are `l10n.Message` values; render them to strings.

User agent: `mautrix-meta` always sends its own fixed desktop agent on the network and only stores the one passed in. So the WebView must use the step's `UserAgent`, not the other way round. Pass that same string back in an `*http.Request` header in the context value `"fi.mau.provision.request"`.

Rules:
- `StartLogin` returns `ErrAlreadyLoggedIn` if a login exists. There is exactly one.
- **Any error returned by the login process halts** (checkpoint, challenge, consent, rate limit, PIN attempts exhausted, anything else). A wrong PIN with attempts left is a step, not an error, and does not halt. Errors from the engine's own input checks happen before the process is called and do not halt.
- The engine rejects a PIN that is not exactly 6 digits (an empty PIN would finish login without history). Skipping history is only the explicit `skip` choice.
- The `LoginProcess` lives in the engine, which the foreground service holds.
- `HistorySetUp` is true only if the login's metadata has a `HistoryDevice` (`metaid.UserLoginMetadata`). The history steps exist only inside the running login process, so a kill between the cookie and PIN steps cannot be resumed.

The fake login mirrors the real one: cookies → `fi.mau.meta.history_restore` (field `history`: `restore`|`skip`) → `fi.mau.meta.history_pin` (field `pin`) → complete. As upstream does, it saves the login before the history steps. A wrong PIN returns the PIN step with "N attempts left".

- [ ] **Step 1: Write failing tests:**
  - the full path ends in `complete`, and `HistorySetUp` is true;
  - a wrong PIN returns the PIN step with the attempts text, the fake saw exactly one attempt, not halted;
  - an empty or 5-digit PIN errors and the fake saw no attempt;
  - a login-time checkpoint error and "attempts exhausted" each halt, and stay halted after reopen;
  - close after the cookie step, reopen → logged in, `HistorySetUp` false, `StartLogin` refused;
  - neither `engine.log` nor any returned error contains the PIN or a cookie value.
- [ ] **Step 2:** Fail. **Step 3:** Implement. **Step 4:** Pass. **Step 5:** Commit `feat: login steps`.

### Task 7: Connect the Meta engine, offline

**Files:** Create `engine/core/meta.go`, `meta_test.go`.

**Interfaces:** Produces `func NewMeta() (bridgev2.NetworkConnector, *connector.Config, error)`.

Start from `connector.ExampleConfig` (YAML), then set:
- `e2ee_backfill: true` (**the default is false, and history would silently be missing**);
- `thread_backfill.batch_delay: 5s` (default 2s);
- `thread_backfill.batch_count: -1` (already the default; set it so every conversation keeps appearing);
- `cache_connection_state: true` (Android restarts processes often; fewer full reconnects).

Leave the rest.

- [ ] **Step 1: Write failing tests:** the config has those four values; `Open` with this network and an empty `DataDir` succeeds and lists no chats.
- [ ] **Step 2:** Fail. **Step 3:** Implement. **Step 4:** `go test ./...` passes.
- [ ] **Step 5:** Prove the no-login start needs no network: `go test -c -o ../build/core.test ./core && unshare -rn ../build/core.test -test.run Meta -test.v` passes. (Replacing `http.DefaultTransport` would prove nothing: messagix builds its own clients.)
- [ ] **Step 6:** Commit `feat: mautrix-meta wiring`.

### Task 8: Mobile binding

**Files:** Create `engine/mobile/mobile.go`, `mobile_test.go`, `engine/build-aar.sh`.

**Interfaces:**
```go
type Listener interface { OnEvent(payload string) }
func Open(dataDir string, key []byte, l Listener) (*Session, error)
// Session: StartLogin(flowID) · SubmitCookies(payload, userAgent) · SubmitInput(payload) → step JSON
//          Chats() · Messages(chatID, beforeMS) → JSON · Send(chatID, text) · MarkRead(chatID)
//          LoadOlder(chatID) bool (at start) · HistorySetUp() bool
//          Halted() string ("" if not) · Resume(confirm) · Close()
```
JSON field names are the Go field names in lowerCamelCase. `flowID` for the WebView login is `"facebook"`. Do not name a parameter `json` (it shadows the package).

`build-aar.sh` follows `~/proton-mail-client/engine/build-aar.sh`: export `ANDROID_HOME`, `ANDROID_NDK_HOME` (NDK 30.0.16248370), `JAVA_HOME=/usr/lib/jvm/java-21-openjdk`, and add `$JAVA_HOME/bin` and `$HOME/go/bin` to `PATH` (`gobind` is not on it). Target `android/arm64` (phone) and `android/amd64` (emulator), `-androidapi 29`, output `android/app/libs/engine.aar`. In `engine/` run `go get -tool golang.org/x/mobile/cmd/gobind`, or bind fails with a missing dependency.

- [ ] **Step 1:** Failing test: an unexported `open` taking a `fakenet` network round-trips a delivered message through `Chats()` JSON.
- [ ] **Step 2:** Fail. **Step 3:** Implement.
- [ ] **Step 4:** `go test ./mobile/` passes; `./build-aar.sh` produces the AAR.
- [ ] **Step 5:** Commit `feat: mobile binding`.

### Task 9: Proof app

**Files:** Create `android/` (copy the Gradle wrapper from `~/proton-mail-client/thunderbird-android`): one activity each for login, chat list and thread, plus `EngineService.kt` (foreground service holding the single `Session`), `EngineApi.kt`, `KeyStore.kt`; the fake `EngineApi` under `src/debug`.

**Manifest:** application ID `dev.quemachine.unifiedmessenger`; `allowBackup="false"` **and** `dataExtractionRules` excluding everything (`allowBackup` alone does not stop device-to-device transfer); permissions `INTERNET`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_SPECIAL_USE`, `POST_NOTIFICATIONS`; service type `specialUse` with the `PROPERTY_SPECIAL_USE_FGS_SUBTYPE` property (`dataSync` is capped at 6 hours a day).

**Key:** 32 random bytes made on first run, wrapped with an AES-GCM key in the Android Keystore, stored wrapped in app-private storage. If a database exists and the key cannot be unwrapped, show an error. Never create a new database over it and never start a login.

**Seam:** Kotlin `EngineApi` interface; the real implementation wraps `mobile.Session`. The fake is Kotlin, debug builds only.

**Login:** the app opens the login screen only when the owner asks. It sets `webView.settings.userAgentString = step.userAgent` before loading `step.url`, and sets matching client hints with androidx.webkit `setUserAgentMetadata` (values: `mautrix-meta`'s `useragent` package). It reads the step's cookies from `CookieManager` only once the URL matches `step.waitForURLPattern`. Right after `SubmitCookies` it calls `CookieManager.removeAllCookies` and `WebStorage.deleteAllData`, so no plaintext copy of the session stays behind. PIN (exactly 6 digits) and choice steps are plain forms. If logged in without history set up, say so on screen.

**Offline guard:** in debug builds the login `WebViewClient` refuses `*.facebook.com`, `*.messenger.com` and `*.fbcdn.net`.

**Other screens:** opening a thread calls `markRead`, and again for a message arriving while it is open. Scrolling to the top calls `loadOlder` and shows "beginning of history" when it says so. A halt replaces every screen's actions with the reason. A log screen shows `engine.log`, so a release build can be checked without adb.

- [ ] **Step 1: Set up the emulator** (none is installed). With the SDK tool under `~/Android/Sdk/cmdline-tools` (the `android` CLI, pass `--no-metrics`), install `emulator` and an android-37 `x86_64` system image and create one AVD. `/dev/kvm` is usable without sudo.
- [ ] **Step 2: Failing instrumented tests:** with the fake, the chat list shows a delivered chat; opening it shows the message and records a `markRead`; a halted session shows the reason and no send box. With the **real** library and no login: the session opens with a key, closes, reopens, and the database file does not start with `SQLite format`. No test opens the login screen.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** `./gradlew :app:connectedDebugAndroidTest` passes; `./gradlew :app:assembleRelease` builds with a local, uncommitted signing key; the release build contains no fake session.
- [ ] **Step 5: Fingerprint check, offline.** In a debug test, load a page served from `127.0.0.1` with the login WebView settings. Record `User-Agent`, `sec-ch-ua*`, `X-Requested-With` and `navigator.userAgentData`, and compare them with `mautrix-meta`'s constants. Write the differences to `docs/webview-fingerprint.md`. The owner reads it before Task 10. A matching user-agent string alone does not mean a matching fingerprint.
- [ ] **Step 6:** Commit `feat: proof app`.

### Task 10: Live run (owner present)

Do not start this task without the owner's explicit go-ahead in that session.

- [ ] **Step 1:** Owner confirms the account is recovered and has had two quiet weeks, with two-factor on, and has reviewed the phone's Magisk root grants and `docs/webview-fingerprint.md`.
- [ ] **Step 2:** On the phone, offline: run the instrumented tests (`connectedDebugAndroidTest`), so the encrypted database is proven on arm64. Then install the **release** APK with `adb install`. A debug build would let anyone with adb read the app's data.
- [ ] **Step 3:** Owner logs in **once** in the WebView and chooses to restore history with the PIN. Do not leave the app between the cookie step and the PIN step.
- [ ] **Step 4:** Check: conversations appear, including encrypted ones; an old encrypted chat loads; a message to a contact the owner picks is sent; a reply arrives; `engine.log` (on the app's log screen) does not contain the text of those messages.
- [ ] **Step 5:** Any warning, checkpoint or logout: stop. No retry. Decide with the owner.
- [ ] **Step 6:** Record the start date in `NOTES.md`. The milestone passes after two quiet weeks of normal use.
