# Instagram DMs Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Instagram direct messages in the shared inbox: log in with cookies (sent from the computer, or typed in the in-app web view), chat list, one-to-one and group chats, text, photos, video, voice, files, new chats, notifications, message requests in the existing "Requests" section, and shared posts or reels as text previews that open in Instagram. Against fakes only.

**Architecture:** One more `core.Engine` with its own data directory, database, key, halt and connect limit, running the real `igconnector.IGConnector` (`go.mau.fi/mautrix-meta/pkg/igconnector`, already in the module cache and in `go.mod` through the mautrix-meta pin) as its `bridgev2.NetworkConnector`: the same embedding as Messenger and WhatsApp, no server. A new package `engine/instagram` holds what is Instagram's (config, profile with halt rules). `core.Profile` (built for WhatsApp) carries the differences; Messenger's behaviour stays the default. The message-request flag is the connector's own, as Messenger's: `igconnector` marks chats in the `PENDING` and `SPAM` folders and handles accept and delete, so the existing request code is reused. Android adds one `Source` (`instagram`) to the existing `Engine` mechanism; the inbox, thread, notification, request and new-chat code is shared. The cookie login reuses `LoginActivity` (now told which network it logs in) and `ComputerLogin`, and `scripts/send-login.py` learns `--site instagram`. Tests use `engine/fakeig`, a thin Instagram variant of `engine/fakenet`; nothing contacts Instagram.

**Tech Stack:** Go (bridgev2, mautrix-meta `igconnector`), gomobile, Kotlin with Android views, Python for the sender script.

**Spec:** `docs/superpowers/specs/2026-12-13-other-networks-design.md` (milestone 3, Instagram half), with `2026-12-13-unified-messenger-design.md`, `2026-12-13-inbox-design.md`, `2026-12-13-media-design.md`, `2026-12-13-cookie-transfer-design.md`.

**Base:** branch `instagram`, from `milestone-1` (a3570da, which has Messenger, Telegram and WhatsApp).

## Embedding check (done while planning, 2026-12-16)

- `go.mau.fi/mautrix-meta/pkg/igconnector` is in `~/go/pkg/mod/go.mau.fi/mautrix-meta@v0.2611.1-0.20261211142633-da2e1c8ec0a3` (the pin the engine already uses). `GOPROXY=off go build go.mau.fi/mautrix-meta/pkg/igconnector` succeeds, so `go.mod` and `go.sum` need no change and stay buildable offline. Nothing is missing.
- `IGConnector` implements `NetworkConnector`, `MaxFileSizeingNetwork` (the engine's cap applies), `DirectMediableNetwork` and `Download` (the engine's file fetch picks it up), and its client implements read receipts, message-request accepting, chat deletion, identifier resolving, user search, group creation, room naming and backfill: everything the engine already uses for Messenger.
- Login flows offered: `instagram` (cookies), plus a native and a password flow that the app never uses. The cookie flow's first step (`Start`) makes no request: it returns the cookie list (required `sessionid`, `csrftoken`, `ds_user_id`; optional `rur`, `shbid`, `shbts`, `mid`, `ig_did`; domain `instagram.com`; URL pattern for the end of the web login). Its `UserAgent` is empty (commented out upstream), so the engine fills in the desktop Chrome one that `messagix/useragent` sends with the connector's own web requests.
- `SubmitCookies` makes real requests (`LoadIndex`, then the connection): tests only reach it through the fake.
- Instagram limits (from `capabilities.go`): text 1000 characters, files 25 MB (`25*1000*1000`), voice `audio/mp4` (and `audio/ogg` only when ffmpeg is present, which a phone lacks), photos jpeg/png/gif/webp, video mp4/quicktime/webm/ogg, edits within 15 minutes.
- The connector does its own retries that the engine's limit does not see: `connectWithRetry` tries up to 10 times with exponential back-off (1 s doubling). It cannot be configured. Recorded as an open risk for the owner.

## Decisions recorded (spec leaves them to the builder)

- **One account**, network ID `instagram`, data in `files/instagram`, own key `instagram.key`, label `Instagram`. The account is "added" once its marker file exists; its engine opens at start only after that (nothing connects before the owner logs in).
- **No extra traffic from the connector** (config in `instagram.New`): `disable_xma_always` true (a shared post, reel or story is never fetched: the connector then gives the preview and the link), `disable_xma_backfill` true, `disable_typing` true (typing needs two extra connections and the app sends none), `thread_backfill.batch_count` 0 (only the inbox's first page of chats arrives; paging through the whole inbox is many requests), `proxy_*` off. Reconnect pacing stays upstream's (full reconnect at most hourly, forced refresh every 20 h).
- **History:** as Messenger: no messages are fetched when a chat appears; `LoadOlder` pages back from the oldest stored message, one request per call, paced by `HistoryDelaySeconds`. A chat with nothing stored says "older messages can load only after a new one arrives". The initial count is a constant in `instagram.Profile`, `0`; the owner can raise it (each new chat then costs one request).
- **Requests:** the connector's `PENDING` and `SPAM` folders become the "Requests" section. Accept and delete go to Instagram (`HandleMatrixAcceptMessageRequest`, `HandleMatrixDeleteChat`). A request is never marked read on the network, gets no notification and takes no reply until accepted: existing behaviour, proven for Instagram in Task 5.
- **Shared posts and reels:** shown as text: the title or caption and the link. The preview image is not fetched or stored. The message's text carries the Instagram link; the app shows `Open in Instagram` under such a message and opens the link (the Instagram app handles `instagram.com` links, a browser otherwise). No schema change: the link is part of the body.
- **Voice** is recorded as `audio/mp4` (the app's default `M4A`), the type Instagram takes without conversion. The source's `maxFileBytes` is 25 000 000. Text over 1000 characters is refused by the library before sending.
- **Not offered:** native or password login, stories, feed, calls, polls, stickers UI, reactions UI, editing UI, typing indicators.

## Global Constraints

- No real account, ever: no login, no real cookie, no read of a real browser cookie store, no request to Instagram or any Meta host from a test. Fakes only (`engine/fakeig`); the Python tests use made-up cookie databases. Instagram shares Meta's infrastructure with the owner's Messenger account: the first real login is the owner's, watching.
- Nothing unpaced reaches the network: connects at most 3 per hour (existing limit, per data directory); no automatic media requests; no fetching of posts, reels, stories; no typing connections; no thread paging.
- A warning on Instagram (checkpoint, challenge, consent, suspended, logged out, rate limited, restricted content, rejected send) stops the Instagram engine only, is recorded on disk and is never retried by itself; Messenger and the other accounts keep running.
- A message is sent from the chat's own account: the source is chosen by the chat's network ID.
- Photos and voice load when scrolled to; video and files on tap; cache 1 GB shared per engine; no media, names or text in logs; engine payload scrubbing stays.
- Every Go task ends with `cd engine && go vet ./... && go test -race -count=1 ./...` (`TestSendWarningHalts` is a known flake under load). Use `GOTMPDIR=~/.cache/go-tmp TMPDIR=~/.cache/go-tmp`. `go.mod`/`go.sum` must not change.
- Android tasks run only their own test classes with `ANDROID_SERIAL=emulator-5556`; the full instrumented run is once, in Task 12. Rebuild the AAR with `engine/build-aar.sh` after Go changes (it is gitignored).
- Hard rules of this session: never `adb` or gradle against `100.64.0.1:5555`; only `emulator-5556`; stop it at the end.
- Shared files (core, store, localmatrix, fakenet, mobile, `Source.kt`, `EngineService.kt`, `ChatListActivity.kt`, `LoginActivity.kt`, `LoginWeb.kt`, `ThreadActivity.kt`, `chat_list.xml`, manifest, `send-login.py`) get small additive edits only. Everything new lives in new files.

## Review Focus

1. Anything that sends a request the owner did not ask for: config flags, share fetching, history, typing (Tasks 1, 7).
2. A warning on Instagram stopping Instagram and nothing else, and a restart staying stopped (Task 3).
3. The cookie login: where cookies travel (adb to an abstract socket, never printed or written), the debug build refusing to load Meta pages, no cookie left in the web view (Tasks 4, 9, 11).
4. A stranger's message: Requests, no notification, no read receipt, no reply box until accepted (Tasks 5, 12).
5. Hostile or odd input: a share with no link or a non-Instagram link, text over 1000 characters, a 25 MB file, a voice of the wrong type (Tasks 6, 7).

---

### Task 1: The connector in the engine

**Files:**
- Create: `engine/instagram/connector.go`, `engine/instagram/connector_test.go`
- Test: `engine/instagram/connector_test.go`

**Interfaces:**
- Produces:
```go
// New makes the Instagram network with upstream's example config, changed so that nothing reaches Instagram that the owner did not ask for.
func New() (bridgev2.NetworkConnector, *igconnector.Config, error)
const FlowCookies = igconnector.FlowIDCookies // "instagram"
```

- [ ] **Step 1: Failing tests** (package `instagram_test`): `TestRealConnectorOpensWithoutNetwork` (`core.Open` with `New()`, 32 zero key bytes, temp dir: no error, `LoggedIn` false, closes); `TestConfigAvoidsUnpacedTraffic` (`DisableXMAAlways`, `DisableXMABackfill`, `DisableTyping` true; `ThreadBackfill.BatchCount` 0; `ProxyMedia` false); `TestOnlyTheCookieFlowIsUsed` (`GetLoginFlows` contains ID `instagram`); `TestCookieStepAsksForTheThreeRequiredCookies` (`core.Open`, `StartLogin("instagram")`: type `cookies`, required IDs exactly `sessionid`, `csrftoken`, `ds_user_id` with domain `instagram.com`, the optional ones not required; no request was possible: the engine has no network).
- [ ] **Step 2:** `cd engine && go test ./instagram/` — expect compile failure.
- [ ] **Step 3:** Implement `New()` like `core.NewMeta` (`yaml.Unmarshal(igconnector.ExampleConfig, &network.Config)`, then the overrides; call `PostProcess` again for the name template).
- [ ] **Step 4:** Tests pass; whole `engine` suite still passes; `git diff --stat engine/go.mod engine/go.sum` is empty.
- [ ] **Step 5:** Commit `feat: embed the Instagram connector`.

### Task 2: A fake Instagram network

**Files:**
- Create: `engine/fakeig/fakeig.go`, `engine/fakeig/fakeig_test.go`
- Modify: `engine/fakenet/fakenet.go` (`Variant`, `SetVariant`, `DeliverPart`), `engine/fakenet/login.go` (variant flow), `engine/fakenet/chats.go` (variant thread type)
- Test: `engine/fakeig/fakeig_test.go`

**Interfaces:**
- Produces: `fakenet.Variant` makes the fake answer as another Meta network: display name and network ID, capabilities function, the cookie flow (ID, cookie names, domain, whether it ends without the history steps) and the thread type of a new one-to-one chat. Messenger's behaviour is the zero value. `fakenet.Network.DeliverPart(chatID, msgID, senderID, part *bridgev2.ConvertedMessagePart)`.
```go
package fakeig
type Network struct{ *fakenet.Network; ... }       // bridgev2.NetworkConnector
func New() *Network                                // ID "instagram"; capabilities are igconnector's own (called with a portal that is not a DM: a DM would touch unexported state), cookie flow "instagram" with igconnector's cookie names
func (n *Network) DeliverShare(chatID, msgID, senderID, title, url string)  // the part igconv gives a shared post when XMA fetching is off: a text part with the link in its HTML, Extra{"external_url": url}
func (n *Network) DeliverMedia(chatID, msgID, senderID string, m Media)    // Media{Kind, Name, MIME string; Size int64; Ref []byte}
func (n *Network) Download(ctx, mediaID, params) (mediaproxy.GetMediaResponse, error) // serves bytes set with SetFile(ref, data), counts Downloads()
```

- [ ] **Step 1: Failing tests:** `TestDeliverStoresAChat`; `TestCookieFlowGivesNoHistoryStep` (`StartLogin("instagram")`, `SubmitCookies` with the three cookies gives `complete`, `LoggedIn` true, the cookies and user agent reached the fake); `TestCapabilitiesAreInstagrams` (a 26 MB file refused, 25 MB accepted; voice `audio/ogg` refused, `audio/mp4` accepted; text of 1001 characters refused); `TestMessengerFakeUnchanged` (the Messenger fake still takes only flow `messenger`, then asks for the history choice); `TestDeliverShareHasAnExternalURL`.
- [ ] **Step 2:** `go test ./fakeig/ ./fakenet/` — expect compile failure.
- [ ] **Step 3:** Implement. All existing `core` tests that use `fakenet` must pass unchanged.
- [ ] **Step 4:** Pass with `-race`; whole suite passes.
- [ ] **Step 5:** Commit `test: fake Instagram network`.

### Task 3: Profile and Instagram halt rules

**Files:**
- Create: `engine/instagram/profile.go`, `engine/instagram/halt_test.go`
- Test: `engine/instagram/halt_test.go`

**Interfaces:**
- Consumes: `core.Profile` and `core.AccountError` (WhatsApp task), `fakeig`.
- Produces:
```go
// Profile is Instagram's: events carry Source "instagram", other engines may share the process.
func Profile() *core.Profile
```
Rules by bridge state (`Status`, `Detail` = the connector's error code): halt and record on `bad-credentials` and `unknown-error` (`IG_CHALLENGE_REQUIRED`, `IG_ACCOUNT_SUSPENDED`, `FB_CHECKPOINT_REQUIRED`, `IG_CONSENT_REQUIRED`, `IG_ACCOUNT_RESTRICTED`, `meta-cookie-removed` and the others), except `meta-connect-error` whose Go error is a transport failure (offline), which stops until restart without a record; nothing for `transient-disconnect`, `connecting`, `connected`. These are Messenger's default rules, which fit the same connector family: `Profile.StateHalt` stays nil and a test pins each code. `AccountErrors`: checkpoint, challenge, consent, suspended, token invalidated ("logged-out"), rate limited, plus `types.ErrContentUnavailable` as `restricted`. `RejectedSend`: `types.ErrContentUnavailable`. `NeverLeft`: `instameow.ErrClientIsNil` or `dgw.ErrSocketNotOpen`. `Backfill` nil (no initial messages). `LoginUserAgent`: `useragent.UserAgent` (new field on `core.Profile`, applied to a cookies step that names none).

- [ ] **Step 1: Failing tests** (fakeig, `SetState` per case): `TestEventsAreTaggedInstagram`; `TestCheckpointHaltsAndIsRecorded` and the same table for each code above; `TestOfflineStopsUntilRestartWithoutRecord` (`Reconnectable` true); `TestTransientDisconnectDoesNotHalt`; `TestRateLimitedSendHalts` (`FailSendsWith(httpclient.ErrRateLimited)`, code `rate-limited`); `TestRestrictedSendHalts` (`types.ErrContentUnavailable`, code `restricted`... and `send-rejected`); `TestHaltSurvivesRestart` (close, `core.Open` again: halted, `Connects()` unchanged); `TestInstagramHaltLeavesMessengerRunning` (a Messenger `fakenet` engine and an Instagram one in one process: halt one, the other still sends); `TestGroupCreationErrors` (`dgw.ErrSocketNotOpen` never left, a timeout may have been created).
- [ ] **Step 2:** `go test ./instagram/ ./core/ -run 'Profile|Tagged|Halt|Offline|Transient|Limited|Restricted|Restart|Messenger|Group'` — expect failure.
- [ ] **Step 3:** Implement `Profile`; add `core.Profile.LoginUserAgent string` and apply it in `core/login.go` (`nextStep`: a cookies step with empty `UserAgent` takes it).
- [ ] **Step 4:** Whole engine suite passes with `-race`. Mutation check: make `transient-disconnect` halt and see its test fail.
- [ ] **Step 5:** Commit `feat: Instagram profile and halt rules`.

### Task 4: Cookie login

**Files:**
- Create: `engine/instagram/login_test.go`
- Modify: `engine/core/login.go` (only if a test finds a gap; the step conversion is already generic)
- Test: `engine/instagram/login_test.go`

**Interfaces:**
- Consumes: Tasks 1-3. Produces: nothing new: proves the existing `StartLogin`, `SubmitCookies` path for Instagram.

- [ ] **Step 1: Failing tests:** `TestCookieStepAsksForInstagramCookies` (fakeig: required IDs, domain, the user agent is the desktop Chrome one); `TestMissingRequiredCookieNeverReachesTheNetwork` (no `csrftoken`: error names the cookie, `CookieCalls()==0`); `TestCookiesReachTheNetworkOnceWithTheUserAgent`; `TestLoginCompletesWithoutHistoryStep` (`complete`, `HistorySetUp` false, `LoggedIn` true); `TestFailedLoginHaltsOnAnAccountError` (`FailCookies(loginerrors.Checkpoint)`: halted `checkpoint`, nothing retried); `TestRateLimitedLoginHalts`; `TestLoginIsOnlyPossibleOnce` (second `StartLogin` after logging in: `ErrAlreadyLoggedIn`); `TestDoubleSubmitReachesNetworkOnce` (`HoldCookies` ... one `ErrLoginBusy`); `TestNoCookieInTheLog` (after a login with a recognisable cookie value, `engine.log` does not contain it).
- [ ] **Step 2:** `go test ./instagram/ -run 'Cookie|Login'` — expect failure where code is missing.
- [ ] **Step 3:** Implement what the tests find (expected: little or none).
- [ ] **Step 4:** Pass with `-race`; whole suite.
- [ ] **Step 5:** Commit `feat: log in to Instagram with cookies`.

### Task 5: Message requests

**Files:**
- Create: `engine/instagram/requests_test.go`
- Test: `engine/instagram/requests_test.go`

**Interfaces:** proves the existing request code (bridge flag, `AcceptRequest`, `DeleteRequest`, `MarkRead`, `sendable`) with the Instagram fake. Produces nothing new unless a test fails.

- [ ] **Step 1: Failing tests** (fakeig `AddChat(id, ChatSpec{Direct: true, Request: true})`): `TestRequestIsInRequests` (chat `Request` true); `TestSpamAndPendingBothAreRequests`; `TestRequestDoesNotNotify` (the `message` event has `Notify`, chat flag already set when sunk); `TestOpeningARequestSendsNoReceipt` (`ReadReceipts()` empty); `TestReplyToARequestRefused` (`ErrRequest`, `Attempts()==0`); `TestAcceptReachesInstagramAndMovesToAll` (`Accepted()`, chat `Request` false); `TestDeleteReachesInstagramAndForgetsTheChat` (`Deleted()`); `TestDeleteOfANormalChatRefused` (`ErrNotRequest`); `TestRequestSurvivesRestart`; `TestAcceptedChatStaysAccepted`.
- [ ] **Step 2:** Run — expect failures only where behaviour is missing.
- [ ] **Step 3:** Implement what fails.
- [ ] **Step 4:** Pass with `-race`.
- [ ] **Step 5:** Commit `test: Instagram message requests`.

### Task 6: Media, history and new chats

**Files:**
- Create: `engine/instagram/media_test.go`, `engine/instagram/history_test.go`, `engine/instagram/newchat_test.go`
- Modify: `engine/core/media.go` only if a test finds a gap (the 25 MB cap comes from the library's capabilities through `fileKind`)

**Interfaces:** proves existing paths with Instagram's types and limits.

- [ ] **Step 1: Failing tests.** Media: `TestPhotoVideoVoiceFileKeepReferences` (kinds and refs, nothing downloaded); `TestFetchWritesTheFile` and `TestSecondFetchMakesNoRequest` (`fakeig.Download`); `TestSendEachKind` (photo jpeg, video mp4, voice `audio/mp4` with the voice flag, audio mp3, file pdf: `Files()` shows the types); `TestVoiceOfTheWrongTypeGoesAsAFile` (`audio/ogg; codecs=opus`); `TestFileOver25MBRefusedBeforeCopy` (sparse 25,000,001 bytes: refused, no row, no copy); `TestTextOver1000Refused` (`Attempts()==0`). History: `TestLoadOlderNeedsAStoredMessage` (`ErrNothingStored`); `TestLoadOlderPagesOnePerCall` (`FetchCount` +1 per call, spaced by the delay); `TestNoInitialFetchWhenAChatAppears` (`FetchCount==0`); `TestEndOfHistory`. New chats: `TestSearchThenStartChat` (`Searches()`, `Resolves()` once; a second start returns the same chat); `TestBlankSearchMakesNoRequest`; `TestStartChatOfAnUnsearchedPersonRefused`; `TestGroupNeedsNameAndTwoPeople`; `TestGroupCreatedOnceAndNamed`; `TestGroupMaybeCreatedAfterAmbiguousFailure`; `TestSendingFromTheRightEngine` (Messenger and Instagram engines, same chat ID).
- [ ] **Step 2:** Run — expect failures only where behaviour is missing.
- [ ] **Step 3:** Implement what fails.
- [ ] **Step 4:** Pass with `-race`; mutation check: raise the cap check by one byte and see the 25 MB test fail.
- [ ] **Step 5:** Commit `test: Instagram media, history and new chats`.

### Task 7: Shared posts and reels as text previews

**Files:**
- Create: `engine/localmatrix/share.go`, `engine/localmatrix/share_test.go`, `engine/instagram/share_test.go`
- Modify: `engine/localmatrix/connector.go` (`storeMessage` and `BatchSend` pass the event's raw content), `engine/localmatrix/intent.go` (one argument)
- Test: `share_test.go` in both packages

**Interfaces:**
- Produces:
```go
// shareText returns the text of a message that shares a post, reel or link, or "" when the message is not one. raw is the event's content as the connector sent it: a share carries "external_url".
func shareText(raw map[string]any, body string) string
```
A share is stored as text only: no media row, so the preview image is never fetched. The text is the connector's caption (title and caption) and the link on its own line; a link that is already in the caption is not repeated; only `http` and `https` links are kept; a share with no usable link keeps the caption alone.

- [ ] **Step 1: Failing tests** (localmatrix, table): `TestShareHasNoMediaRow`; `TestShareTextKeepsTitleAndLink`; `TestLinkIsNotRepeated`; `TestNonHTTPLinkIsDropped` (`javascript:`, `file:`, `intent:`); `TestShareWithoutLinkKeepsCaption`; `TestPlainMessageUnchanged`; `TestHistoryShareIsTheSame` (the same through `BatchSend`). Instagram: `TestSharedPostShowsAsTextWithItsLink` (fakeig `DeliverShare`: one message, no media, body has the title and the URL, no download made); `TestShareNeverFetchesAnything` (`Downloads()` empty).
- [ ] **Step 2:** Run — expect failure.
- [ ] **Step 3:** Implement. Messenger's shares keep working: the existing `sharePartPrefix` check stays.
- [ ] **Step 4:** Whole engine suite passes with `-race`.
- [ ] **Step 5:** Commit `feat: shared Instagram posts show as text previews`.

### Task 8: Bindings and the AAR

**Files:**
- Create: `engine/mobile/instagram.go`, `engine/mobile/instagram_test.go`
- Test: `engine/mobile/instagram_test.go`

**Interfaces:**
- Produces (Go, bound as Kotlin `Mobile.openInstagram`):
```go
const Instagram = "instagram"
func OpenInstagram(dataDir string, key []byte, l Listener) (*Session, error)
```

- [ ] **Step 1: Failing tests:** `TestInstagramEventsAreTagged` (open through the package's seam `openWith(dataDir, key, l, fakeig.New(), instagram.Profile())`, deliver, the listener's JSON has `"network":"instagram"`); `TestSessionsAreIndependent` (Messenger session and Instagram session: halt one, the other `Halted()==""`); `TestStartLoginInstagramGivesCookieStepJSON` (fake: step JSON has the cookies list and a user agent); `TestOpenInstagramOpensWithoutNetwork` (the real one, temp dir: not logged in).
- [ ] **Step 2:** `go test ./mobile/` — expect compile failure.
- [ ] **Step 3:** Implement. Then `engine/build-aar.sh`; confirm the generated class has `openInstagram`.
- [ ] **Step 4:** `go vet ./... && go test -race -count=1 ./...`.
- [ ] **Step 5:** Commit `feat: Instagram in the mobile bindings`.

### Task 9: The cookie sender learns Instagram

**Files:**
- Modify: `scripts/send-login.py` (`--site`), `scripts/test_send_login.py`
- Test: `python3 -m pytest scripts/test_send_login.py`

**Interfaces:**
- Produces: `--site facebook` (default, unchanged) or `--site instagram`: host `.instagram.com`, cookies `sessionid`, `csrftoken`, `ds_user_id` required and `rur`, `shbid`, `shbts`, `mid`, `ig_did` sent when present. `read_cookies(db, keyring_password, site=FACEBOOK)` keeps its default. The host hash check of newer Chromium cookie versions uses the site's host. Nothing prints a value.

- [ ] **Step 1: Failing tests** (made-up databases only): `test_reads_the_instagram_cookies`; `test_optional_instagram_cookies_are_sent_when_present_and_skipped_when_not`; `test_instagram_refuses_when_sessionid_missing` (message names `sessionid`, no value); `test_instagram_cookie_of_facebook_host_is_ignored`; `test_facebook_default_unchanged`; `test_main_site_flag_selects_instagram` (no value printed); `test_unknown_site_refused`.
- [ ] **Step 2:** `python3 -m pytest scripts/test_send_login.py -q` — expect failures.
- [ ] **Step 3:** Implement with a small `Site` table.
- [ ] **Step 4:** All Python tests pass.
- [ ] **Step 5:** Commit `feat: send Instagram cookies from the computer`.

### Task 10: Android: the Instagram source

**Files:**
- Create: `android/app/src/main/java/dev/quemachine/unifiedmessenger/Instagram.kt`, `android/app/src/androidTest/java/dev/quemachine/unifiedmessenger/InstagramSourceTest.kt`, `.../InstagramSupport.kt`
- Modify: `EngineService.kt` (`Engine`: `instagramFactory`, `addInstagram`, `callFor`; reset), `Networks.kt` (`networkLabel` knows `instagram`)

**Interfaces:**
- Produces:
```kotlin
object InstagramAccount {
    const val NETWORK = "instagram"
    fun dir(context): File; fun added(context): Boolean; fun add(context)   // marker file; idempotent
}
interface EngineBacked { val api: EngineApi }      // implemented by WhatsAppSource and InstagramSource
class InstagramSource(override val api: EngineApi) : Source, EngineBacked  // network "instagram", label "Instagram", maxFileBytes 25_000_000, groupNotice "not end-to-end encrypted", voice M4A
fun openInstagramEngine(context, listener): EngineApi   // Mobile.openInstagram(files/instagram, key from instagram.key)
fun instagramSources(context): List<((String) -> Unit) -> Source>   // empty until added
// Engine
fun addInstagram(context)                                           // adds the marker and opens the engine now
fun <T> callFor(context, network: String, work: (EngineApi) -> T, done: (Result<T>) -> Unit)  // runs work on that network's own engine ("messenger": the main one)
```

- [ ] **Step 1: Failing tests** (`InstagramSourceTest`, fakes behind `FakeEngineApi`): `labelIsInstagram`; `chatsMergeWithMessengersNewestFirst` (same chat ID in both: two rows, keyed `(messenger,c1)`, `(instagram,c1)`); `sendGoesToTheChatsEngine`; `retryAndMarkReadGoToTheChatsEngine`; `eventsAreRoutedByNetwork` (an event tagged `instagram` marks only that source's chat); `oneHaltedOtherRuns`; `addedOnce` (marker file); `nothingOpensWhenNotAdded` (`instagramSources` empty on a fresh install); `keyIsSeparate` (the key file differs from Messenger's and WhatsApp's); `callForReachesTheNetworksOwnEngine`.
- [ ] **Step 2:** `cd android && ANDROID_SERIAL=emulator-5556 ./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=dev.quemachine.unifiedmessenger.InstagramSourceTest` — expect compile failure.
- [ ] **Step 3:** Implement. `WhatsAppSource` gains `EngineBacked` (one word); `Engine.waitWhatsApp` keeps working.
- [ ] **Step 4:** Class passes; `WhatsAppSourceTest` still passes.
- [ ] **Step 5:** Commit `feat: an Instagram source`.

### Task 11: Android: logging in

**Files:**
- Create: `android/app/src/androidTest/java/dev/quemachine/unifiedmessenger/InstagramLoginTest.kt`
- Modify: `LoginActivity.kt` (reads the network from its intent, default `messenger`: flow, engine and pending step per network; the sender instruction names `--site instagram`), `LoginWeb.kt` (debug builds also refuse `instagram.com`, `cdninstagram.com`, `fbcdn.net`), `ChatListActivity.kt` and `res/layout/chat_list.xml` (button `Add Instagram` while not added; `Log in to Instagram` while added and not logged in), `EngineService.kt` (`pendingStep` kept per network)

**Interfaces:**
- Consumes: Task 10. Produces: `LoginActivity.intent(context, network)`; `Engine.pendingStepFor(network)`.

- [ ] **Step 1: Failing tests** (`InstagramLoginTest`, fake engine scripted with the Go fake's step shapes): `cookieStepOffersTheTwoWays` (From a computer, In this app; nothing started before a choice); `computerCodeNamesTheInstagramSite` (text says `--site instagram`); `cookiesFromTheComputerGoToInstagramsEngineOnly` (Messenger fake saw nothing); `completeClosesAndAccountIsLoggedIn`; `refusedLoginShowsTheEngineMessageAndAsksNothingMore` (fake throws the checkpoint message: shown, `submitCookies` count unchanged after 2 s); `leavingKeepsNoCookiesInTheWebView`; `blockedHostsInDebug` (`LoginWeb.blocked("https://www.instagram.com/")` true; Messenger's still true); `addInstagramShownUntilAdded`; `loginButtonShownWhenNotLoggedIn`; `messengerLoginUnchanged` (existing `LoginScreenTest` passes).
- [ ] **Step 2:** `ANDROID_SERIAL=emulator-5556 ./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=dev.quemachine.unifiedmessenger.InstagramLoginTest` — expect compile failure.
- [ ] **Step 3:** Implement with plain views like `LoginActivity`.
- [ ] **Step 4:** Passes, with `LoginScreenTest`, `LoginWebTest`, `ComputerLoginTest`, `ChatListTest` still passing.
- [ ] **Step 5:** Commit `feat: log in to Instagram from the app`.

### Task 12: Android: inbox, requests, share links; whole-branch checks

**Files:**
- Modify: `ThreadActivity.kt` (a message whose text holds an `instagram.com` link shows `Open in Instagram`), `res/layout/message.xml` (one view), `Models.kt` only if needed (`instagramLink(body)` helper in `Instagram.kt`)
- Test: `androidTest/.../InstagramInboxTest.kt` (new); existing `ChatListTest`, `ThreadTest`, `NotificationTest`, `MediaTest`, `SendMediaTest`, `RequestTest`, `NewChatTest` keep passing

**Interfaces:**
- Produces: `fun instagramLink(body: String): String?` (the first `http(s)://[www.]instagram.com/...` link, nothing else).

- [ ] **Step 1: Failing tests** (`InstagramInboxTest`): `threadNamesInstagram` (header `via Instagram`); `haltShowsOnInstagramAlone` (halt of Instagram: banner names `Instagram`, Messenger chats still open and send); `requestsAreInRequests` (a stranger's chat is in Requests, not All or Unread, no reply box until accepted; accept calls only Instagram's `acceptRequest`; delete note says `Instagram`); `strangerDoesNotNotify`; `notificationNamesInstagramAndRepliesToIt`; `shareShowsOpenInInstagram` (a body with a title and `https://www.instagram.com/reel/abc/` shows the button; tapping starts `ACTION_VIEW` with that URL, checked with an intent hook, nothing launched); `onlyInstagramLinksOpen` (`https://evil.example/`, `intent://`, `javascript:` do not show it; `instagram.com.evil.example` does not match); `voiceIsM4A`; `groupAndDirectBothOpen`; `mediaKindsLoadAsInMessenger`; `newChatCanGoToInstagram` (`NewChatActivity` offers Instagram among accounts and `startChat` reaches only it).
- [ ] **Step 2:** Run `InstagramInboxTest` — expect failure.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** `InstagramInboxTest` passes. Then once: `go vet ./... && go test -race -count=1 ./...` in `engine`, `python3 -m pytest scripts/`, rebuild the AAR, start the emulator (below), run the full `connectedDebugAndroidTest` on `emulator-5556`; every earlier test must still pass (the flaky `LoginScreenTest.leavingClosesTheSocket` may fail once: rerun it alone). Stop the emulator that was started here.
- [ ] **Step 5:** Commit `feat: Instagram in the inbox`.

**Emulator:** `ANDROID_HOME=$HOME/Android/Sdk $ANDROID_HOME/emulator/emulator -avd um -port 5556 -no-window -no-audio -read-only -no-snapshot &`; wait with `ANDROID_SERIAL=emulator-5556 adb wait-for-device` and `getprop sys.boot_completed`. Stop with `adb -s emulator-5556 emu kill`. Never touch another device (the owner's phone is `100.64.0.1:5555`).

## Where the build differs from this plan

- Task 2: `fakenet` gained `DeliverConverted` (a part made by a function with the portal) beside `DeliverPart`; `fakeig` uses it. The ogg voice case of `CapabilitiesAreInstagrams` was dropped: whether the connector takes ogg depends on ffmpeg being installed on the machine running the test, so only the mp4 voice is asserted.
- Task 2: nothing in bridgev2 or igconnector enforces the 1000 character limit (they only advertise `MaxTextLength`), so `core.Engine.Send` now refuses a text over the chat's advertised limit with `core.ErrTooLong`. This is engine-wide: Messenger (20000) and WhatsApp (65536) get the same check, with a test each.
- Task 3: Instagram reads connection states as Messenger does (`core.DefaultStateHalt`, exported for this), plus one rule of its own: `dgw-main-stream-closed` stops the engine until Reconnect and records nothing. `core.Profile` gained `LoginUserAgent` (the cookie step carries the library's user agent, because the connector sends none) and `SharePreviews`.
- Task 4: `fakenet` gained `HoldCookies` for the double-submit test.
- Task 6: the connector lists photos, video, audio and voice for a web session and no generic file, so a document or an image format it does not take is refused before it is copied (`this chat takes no files`); the tests say so. The plan's `SendEachKind` covers the four kinds that are taken.
- Task 7: the connector's exact text for a share was not observed (no real account): `shareText` takes the markup that the library's HTML-to-text conversion produces (bold, a markdown link or an autolink) out of the caption, removes the line that is only the share's own link, and appends the link cleaned (no query, fragment or credentials; http and https only). What a real share looks like is on the after-the-tasks list. The preview image part has no row.
- Task 11: `Engine.pendingStep` stayed as Messenger's property over a per-network map, so no existing caller changed.
- Task 12: `ThreadActivity.startLink` is the hook that tests use to see the intent of Open in Instagram.

## After the tasks: checks that need a real account (owner watching; not done here)

Log in with cookies from the computer (`scripts/send-login.py --site instagram`) and see the chats the first inbox page brings; receive and send each of text, photo, video, voice (check it shows as a voice note), file, in a one-to-one chat and a group; confirm a stranger's message lands in Requests with no notification and that accept and delete work on Instagram; start a chat by searching a name; open a shared reel and see the text preview and that `Open in Instagram` opens the right post; confirm what the connector's own retries do when the network is down (10 attempts with back-off); confirm the official app's notifications are off for messages and on for calls; one week of use with no warning. Meta is one company: do this after Messenger's quiet weeks, not before.

## Self-review notes

- Spec coverage: DMs one-to-one and group, text and media (6); new chats (6); notifications (12, existing Notifier); requests (5, 12); shared post as a preview that opens in Instagram (7, 12); cookie login and transfer to the phone (4, 9, 11); halt per account (3, 12); Instagram's own source and label (10); embedding check recorded (header).
- Out of scope and not built: stories, feed, calls, native and password login, reactions and editing UI, typing, history beyond the first inbox page and back-paging.
