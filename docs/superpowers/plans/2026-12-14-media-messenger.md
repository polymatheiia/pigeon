# Media and New Chats (Messenger) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Receive and send photos, video, voice messages and files in Messenger, and start one-to-one and group chats.

**Architecture:** The engine stores a reference per file and fetches the file only when the screen asks, into an app-private cache. Sending copies the file into that cache and hands it to the library through `DownloadMedia`. Screens reach all of it through `Source`, so the fake source tests them without an account.

**Tech Stack:** Go (mautrix-meta bridgev2), gomobile, Kotlin with Android views, SQLCipher store.

**Spec:** `docs/superpowers/specs/2026-12-13-media-design.md`

**Base:** branch off `milestone-2`. Telegram (TDLib) parts belong to plan B and are not here.

## Global Constraints

- Emulator and fake data only. Every gradle and adb command sets `ANDROID_SERIAL=emulator-5554`. Never run `connectedDebugAndroidTest` on the phone.
- No file is requested unless something on screen asked for it. Converting a message makes zero requests.
- Photos and voice load when scrolled to; video and files load on tap.
- Cached media: at most 1 GB (`1 shl 30` bytes), oldest used removed first.
- Media stays in app-private storage. It reaches the gallery or another app only when the owner saves or shares it.
- No media, file names or message text in logs.
- A failed send is never retried on its own. Nothing is sent twice.
- Camera and microphone are asked for when first used. No storage permission.
- Size limits: 25,000,000 bytes in plain chats, 100,000,000 bytes in end-to-end encrypted chats.
- Each task ends with `cd engine && go vet ./... && go test -race ./...` (Go tasks) or `ANDROID_SERIAL=emulator-5554 ./gradlew connectedDebugAndroidTest` from `android/` (app tasks).

## Review Focus

1. A file name with `/`, `..`, 300 characters or nothing: the file is stored under a hash of the message ID, and the name is only displayed (Tasks 3, 7).
2. A double tap on Send or Retry, or a recreated share screen: exactly one send (Tasks 4, 9).
3. A shared source that is unreadable or empty: an error on screen and nothing sent (Tasks 4, 9).
4. A fetch cut off half way: no partial file is ever served from the cache (Task 3).
5. A message unsent while its file is cached or being fetched: the file is removed and does not come back (Task 3).

---

### Task 1: Store media references

**Files:** Modify `engine/store/store.go` (schema version 3), Test `engine/store/store_test.go`

**Interfaces — Produces:**
```go
type Media struct {
	Kind, Name, MIME string // Kind: photo|video|voice|audio|file
	Size             int64
	Ref              []byte // network media ID; empty for a file we sent
	Path             string // cached file, "" if not fetched
}
// Message gains: Media *Media  (nil for text)
func (s *Store) SetMediaPath(ctx context.Context, messageID, path string, usedMS int64) error
func (s *Store) EvictMedia(ctx context.Context, limit int64) (paths []string, err error)
```
Table `um_media(message_id TEXT PRIMARY KEY, kind, name, mime, size BIGINT, ref BLOB, path TEXT, used_ms BIGINT)`. `Messages` joins it. `DeleteMessage` and `DeleteChat` remove rows and return the cached paths (`(paths []string, err error)`; update callers).

- [ ] **Step 1: Failing tests**: `TestMediaRoundTrip` (all fields equal after `UpsertMessage` + `Messages`); `TestUpgradeFromVersion2KeepsMessages`; `TestRedeliveryKeepsCachedPath` (a second upsert leaves `Path`); `TestDeleteReturnsMediaPaths` (message and chat); `TestEvictRemovesOldestUsedFirst` (three 400-byte files, limit 1000, only the oldest is returned and its `Path` is now ""); `TestEvictSkipsPendingSends`.
- [ ] **Step 2:** `cd engine && go test ./store/` — expect compile failure.
- [ ] **Step 3:** Implement. Eviction sums `size` over rows with a non-empty `path`.
- [ ] **Step 4:** Tests pass.
- [ ] **Step 5:** Commit `feat: store media references`.

### Task 2: Keep the reference when a message arrives

**Files:** Modify `engine/localmatrix/connector.go` (lines 34-36, 148-154), the message-storing code in `engine/localmatrix`; Test `engine/localmatrix/connector_test.go`, `engine/core/media_test.go`

**Interfaces — Consumes:** `store.Media`. **Produces:** `GenerateContentURI` returns `mxc://<serverName>/m` + base64url(mediaID); `ParseContentURI` reverses it. Every other URI stays unsupported.

- [ ] **Step 1: Failing tests**: `TestContentURIRoundTrip`; `TestImageKeepsReference` (kind `photo`, name, MIME, size, `Ref` equal to the media ID); `TestVoiceKind` (`MSC3245Voice` set gives `voice`, unset gives `audio`); `TestStickerIsPhoto`; `TestEncryptedFileURLIsRead` (URI in `content.File.URL`); `TestEditKeepsReference`; `TestPlaceholderHasNoMedia`. In `media_test.go`, keep `TestAttachmentsAreNotRequested` unchanged and add the assertion that the converted part's URL parses back to a media ID.
- [ ] **Step 2:** `go test ./localmatrix/ ./core/` — expect failures.
- [ ] **Step 3:** Implement. `UploadMedia` and `UploadMediaStream` keep returning the placeholder without calling back. Shares (XMA) stay labels: `MetaConnector.Download` has no case for them. Messages stored before this task stay labels until loaded again.
- [ ] **Step 4:** Tests pass.
- [ ] **Step 5:** Commit `feat: keep media references`.

### Task 3: Fetch a file on demand

**Files:** Create `engine/core/media.go`; Modify `engine/core/engine.go`, `engine/core/inbox.go` (delete paths); Test `engine/core/fetch_test.go`

**Interfaces — Consumes:** `Store.SetMediaPath`, `Store.EvictMedia`, `ParseContentURI` encoding. **Produces:**
```go
func (e *Engine) FetchMedia(ctx context.Context, messageID string, progress func(done, total int64)) (path string, err error)
func (e *Engine) CancelMedia(messageID string)
var ErrMediaGone = errors.New("media is no longer available")
// field for tests, defaults to (*connector.MetaConnector).Download:
download func(context.Context, networkid.MediaID, map[string]string) (mediaproxy.GetMediaResponse, error)
```
Files live in `<dataDir>/media/<hex sha256(messageID)>`, mode 0600, written as `.tmp` and renamed. Handle `*mediaproxy.GetMediaResponseData` (copy `Reader`) and `*mediaproxy.GetMediaResponseFile` (run `Callback` on the temp file). Set `MsgConv.MaxFileSize = 100_000_000`.

- [ ] **Step 1: Failing tests** with a fake `download`: `TestFetchWritesFile`; `TestSecondFetchMakesNoRequest`; `TestConcurrentFetchesDownloadOnce`; `TestFailedFetchLeavesNoFile` (reader errors half way; directory empty; `Path` ""); `TestOpenRemovesTempFiles`; `TestCancelStopsFetch`; `TestUnsentDuringFetchLeavesNoFile`; `TestDeleteRemovesCachedFile`; `TestHostileNameIsNotAPath` (name `../../x` still lands in `media/`); `TestNotFoundIsErrMediaGone` (`mautrix.MNotFound`); `TestFetchEvictsOverLimit`.
- [ ] **Step 2:** `go test ./core/ -run Fetch` — expect compile failure.
- [ ] **Step 3:** Implement. One in-flight entry per message ID holding its cancel function.
- [ ] **Step 4:** Tests pass with `-race`.
- [ ] **Step 5:** Commit `feat: fetch media on demand`.

### Task 4: Send a file, and retry a failed send

**Files:** Modify `engine/core/media.go`, `engine/core/engine.go` (`Send`, line 262), `engine/localmatrix/intent.go:180-186`; Test `engine/core/send_media_test.go`

**Interfaces — Produces:**
```go
func (e *Engine) SendFile(ctx context.Context, chatID, sourcePath, kind, mime, name string) (messageID string, err error)
func (e *Engine) Retry(ctx context.Context, messageID string) (string, error) // text or file, status "failed" only
var ErrTooLarge = errors.New("file is too large")
```
`SendFile` copies the source into `media/` before anything else, then returns the ID after queueing the event, like `Engine.Send` (`core/engine.go:262`): same statuses, and `ErrRequest` on a message request. Outgoing URI: `mxc://<serverName>/f<hex name in media/>`; `DownloadMedia` and `DownloadMediaToFile` serve only a plain file name inside `media/`. Content: `FileName` and `Body` both the name (no caption). Voice: `m.audio`, `MSC3245Voice`, `audio/mp4`. A MIME type outside the library's list for its kind (`connector/capabilities.go:278-309`) is sent as `file`.

- [ ] **Step 1: Failing tests** against `fakenet`: `TestSendFileStoresAndDelivers`; `TestSendSurvivesDeletedSource`; `TestEmptyOrUnreadableSourceSendsNothing`; `TestTooLarge` (25,000,001 plain and 100,000,001 encrypted give `ErrTooLarge`, no network call, no row); `TestDownloadMediaRejectsPathEscape`; `TestRetryOnlyFailed` (`sent` and `unknown` are refused); `TestDoubleRetrySendsOnce`; `TestUncertainFailureIsUnknown`; `TestInterruptedSendIsUnknownOnReopen`; `TestSendFileOnRequestIsRefused`.
- [ ] **Step 2:** `go test ./core/ -run 'Send|Retry'` — expect failure.
- [ ] **Step 3:** Implement. `Retry` claims the row with one conditional update (`failed` to `pending`) before sending, and replaces the old row with the new message.
- [ ] **Step 4:** Tests pass.
- [ ] **Step 5:** Commit `feat: send files and retry`.

### Task 5: Search people, start a chat, create a group

**Files:** Create `engine/core/newchat.go`; Test `engine/core/newchat_test.go`

**Interfaces — Produces:**
```go
type Person struct{ ID, Name string }
func (e *Engine) Search(ctx context.Context, query string) ([]Person, error)
func (e *Engine) StartChat(ctx context.Context, personID string) (chatID string, err error)
func (e *Engine) CreateGroup(ctx context.Context, name string, personIDs []string) (chatID string, err error)
```
Use the login's client as bridgev2's `UserSearchingNetworkAPI`, `IdentifierResolvingNetworkAPI` (`ResolveIdentifier(ctx, id, true)`, encrypted 1:1) and `GroupCreatingNetworkAPI` (unencrypted), then create the portal so the chat is in the store before returning. Code: `mautrix-meta/pkg/connector/startchat.go`.

- [ ] **Step 1: Failing tests** with a fake client: `TestBlankSearchMakesNoRequest`; `TestSearchReturnsPeople`; `TestStartChatIsStored`; `TestStartChatTwiceGivesOneChat`; `TestGroupNeedsNameAndTwoPeople`; `TestStoppedEngineMakesNoRequest`.
- [ ] **Step 2:** `go test ./core/ -run 'Search|Chat|Group'` — expect compile failure.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Tests pass.
- [ ] **Step 5:** Commit `feat: search and create chats`.

### Task 6: Bindings, Source and fakes

**Files:** Modify `engine/mobile/mobile.go` (+ test), `EngineApi.kt`, `Source.kt`, `Models.kt`, `debug/.../FakeEngineApi.kt`, `debug/.../FakeSource.kt`

**Interfaces — Consumes:** Tasks 3-5. **Produces:**
```kotlin
enum class MediaKind { PHOTO, VIDEO, VOICE, AUDIO, FILE }
data class Media(val kind: MediaKind, val name: String, val mime: String, val size: Long, val path: String)
data class Person(val id: String, val name: String)
// Message gains: val media: Media? = null
// Source gains:
fun fetch(messageID: String): String
fun cancel(messageID: String)
fun sendFile(chatID: String, path: String, kind: MediaKind, mime: String, name: String): String
fun retry(messageID: String): String
fun search(query: String): List<Person>
fun startChat(personID: String): String
fun createGroup(name: String, personIDs: List<String>): String
val groupNotice: String   // Messenger: "not end-to-end encrypted"
val maxFileBytes: Long    // 100_000_000 for Messenger; the engine still enforces 25 MB in plain chats
```
Message JSON gains `"media":{"kind","name","mime","size","path"}`, omitted for text. Progress is a listener event: type `progress`, `messageID`, `status` = `"done/total"`.

- [ ] **Step 1: Failing tests**: `TestMessagesJSONCarriesMedia`, `TestTextHasNoMediaKey`, `TestProgressEvent` (Go); `parseMessages` with and without `media` (instrumented, in `ThreadTest.kt`).
- [ ] **Step 2:** Run both suites — expect failure.
- [ ] **Step 3:** Implement. `FakeSource` records every call and can be told to fail or stall a fetch or send.
- [ ] **Step 4:** Both suites pass; rebuild the `.aar`.
- [ ] **Step 5:** Commit `feat: media in the source interface`.

### Task 7: Show and open media in a thread

**Files:** Modify `ThreadActivity.kt`, `res/layout/message.xml`, `AndroidManifest.xml` (FileProvider over `media/` only); Create `MediaView.kt`, `res/xml/file_paths.xml`; Test `MediaTest.kt`

**Interfaces — Consumes:** Task 6.

- [ ] **Step 1: Failing tests**: `photoAndVoiceFetchWhenShown`; `offScreenPhotoIsNotFetched`; `videoAndFileWaitForTap`; `failedFetchShowsRetryAndDoesNotRepeat` (one call until tapped, text "Unavailable. Tap to retry"); `progressAndCancel`; `failedSendHasRetryButton`; `longOrEmptyNameIsOneLine` (empty shows "File"); `saveAndShareOnlyOnTap`.
- [ ] **Step 2:** Run `MediaTest` — expect failure.
- [ ] **Step 3:** Implement. At most 2 fetches at once. Decode photos at view size. `MediaPlayer` for voice and audio; video and files open with `ACTION_VIEW`; "Save" uses `ACTION_CREATE_DOCUMENT`.
- [ ] **Step 4:** Tests pass.
- [ ] **Step 5:** Commit `feat: media in threads`.

### Task 8: Send from gallery, files, camera and microphone

**Files:** Modify `ThreadActivity.kt`, `res/layout/thread.xml`, `AndroidManifest.xml`; Create `Outgoing.kt`, `Recorder.kt`; Test `SendMediaTest.kt`

**Interfaces — Produces:** `fun prepare(context: Context, uri: Uri, asFile: Boolean): Prepared` with `data class Prepared(val path: String, val kind: MediaKind, val mime: String, val name: String)`; throws with a message for the screen.

- [ ] **Step 1: Failing tests**: `photoIsCompressed` (4000x3000 input gives long edge 2048, JPEG, EXIF rotation applied); `sendAsFileKeepsBytes`; `emptyUriThrows`; `oversizeShowsMessage`; `doubleTapSendsOnce`; `voiceRecordingIsAudioMp4`; `microphoneAskedOnFirstRecord`; `cancelledPickerSendsNothing`.
- [ ] **Step 2:** Expect failure.
- [ ] **Step 3:** Implement: `PickVisualMedia`, `OpenDocument`, `TakePicture` into an app file (do not declare `CAMERA`), `MediaRecorder` AAC in MP4. JPEG quality 85. Delete temporary copies after the send call returns.
- [ ] **Step 4:** Tests pass.
- [ ] **Step 5:** Commit `feat: send media`.

### Task 9: Share from other apps

**Files:** Create `ShareActivity.kt`; Modify `AndroidManifest.xml` (`SEND`, `SEND_MULTIPLE`, `*/*`); Test `ShareTest.kt`

**Interfaces — Consumes:** `prepare`, `Inbox.chats()`, `Source.send`/`sendFile`.

- [ ] **Step 1: Failing tests**: `shareAsksChatThenConfirms` (no send before confirm; the dialog names the chat); `cancelSendsNothing`; `recreateDoesNotSendAgain`; `relaunchFromRecentsIsIgnored` (`FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY`); `unreadableUriShowsError`; `textShareSendsText`; `appLockStillApplies`.
- [ ] **Step 2:** Expect failure.
- [ ] **Step 3:** Implement. Copy the shared content on arrival, before the chat is picked.
- [ ] **Step 4:** Tests pass.
- [ ] **Step 5:** Commit `feat: share into a chat`.

### Task 10: New chat and new group

**Files:** Create `NewChatActivity.kt`, `res/layout/new_chat.xml`; Modify `ChatListActivity.kt`, `chat_list.xml`, manifest; Test `NewChatTest.kt`

**Interfaces — Consumes:** `search`, `startChat`, `createGroup`, `groupNotice`.

- [ ] **Step 1: Failing tests**: `typingDoesNotSearch`; `submitSearchesOnce`; `onePersonOpensThread`; `groupNeedsNameAndTwo`; `groupNoticeShownBeforeCreate` ("not end-to-end encrypted"); `doubleTapCreatesOnce`; `failedCreateStaysOnScreen`.
- [ ] **Step 2:** Expect failure.
- [ ] **Step 3:** Implement.
- [ ] **Step 4:** Both suites pass.
- [ ] **Step 5:** Commit `feat: new chats`.

## After the tasks: checks on the phone (owner watching, only after milestone 1 passes)

Try each once: fetch each kind, fetch an old file, send each kind in a plain and an encrypted chat, confirm a recording shows as a voice message, search, start a chat, create a group. Then one week of normal use with no warning.
