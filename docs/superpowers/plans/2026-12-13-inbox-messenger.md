# Shared inbox on Messenger (M2 plan A) Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Make Messenger usable daily: unread and mute, message requests, notifications with reply, staying connected, all behind a source interface that Telegram (plan B) plugs into.

**Architecture:** The Go engine keeps unread and request state in its own `um_` tables and marks which events should notify. The app talks to one `Source` per network; `Inbox` merges them; a `Notifier` in the process posts notifications. A fake second source exists in debug builds only.

**Tech Stack:** Go (mautrix `bridgev2`, mautrix-meta), gomobile, Kotlin with framework views (no AndroidX UI), Espresso.

**Spec:** `docs/superpowers/specs/2026-12-13-inbox-design.md`, on top of `2026-12-13-unified-messenger-design.md`. Plan B covers Telegram (login, TDLib, Telegram rules for unread, mute and requests).

## Global Constraints

- All testing is on the emulator with fake data. **Every gradle and adb command targets `ANDROID_SERIAL=emulator-5554`**: the daily phone is also on adb. Never run `connectedDebugAndroidTest` against the phone. Nothing from this plan is installed on the phone before the milestone 1 run passes (2026-12-27 at the earliest).
- No reconnect or crash loop: at most **3 connects an hour** from app starts, counted on disk. An account warning stops Messenger on disk with no retry.
- A reply must never reach a different chat from the one the notification or screen shows. A chat is `(network, id)` everywhere.
- A failed reply is never retried by itself.
- The app sends nothing on its own. No new requests to Meta beyond those the spec names (`MaxInitialMessages` stays 0).
- Events never carry message text. No message text, cookies or keys in logs.
- Lock screen follows Android's own setting.
- Exact copy: `Messenger stopped, tap to reconnect`; filter names `All`, `Unread`, `Requests`; network label `Messenger`.
- Show the owner the diff before each commit.

**Commands:**
- Go: `cd engine && go vet ./... && go test ./...`
- AAR (before any app build after a Go change): `engine/build-aar.sh`
- Emulator: `~/Android/Sdk/emulator/emulator -avd um -port 5554 -no-window` (background), then `adb -s emulator-5554 get-state` prints `device`.
- App tests: `cd android && ANDROID_SERIAL=emulator-5554 ./gradlew connectedDebugAndroidTest`

## Known limits (state them to the owner, do not fix here)

- A non-encrypted chat with no stored message may miss, and not notify, messages sent while offline: catch-up fetches nothing for it. Fetching would add a request for every thread.
- The database upgrade is tested by a Go test on a version 1 database, not on the emulator as the spec says.

## Review Focus

1. Two networks with the same chat id: a notification reply goes to the one it was posted for (Task 8).
2. A reply tapped while the engine is still connecting or stopped: the notification says it was not sent and keeps the text; nothing is retried (Task 8).
3. A message arriving while its thread is on screen does not notify; one arriving after leaving does (Task 7).
4. A deleted request whose sender writes again: it comes back as a request, with no old messages (Task 3).
5. A damaged `connects` file or a clock moved back: the engine waits, never connects past the limit, never waits more than one window (Task 4).

## File Structure

| File | Responsibility |
|---|---|
| `engine/store/02-inbox.sql` | Upgrade to version 2 |
| `engine/core/inbox.go` | Mute, mark read, message requests |
| `engine/core/connects.go` | Connect limit and reconnect |
| `app/.../Source.kt` | `Source`, `MessengerSource`, `Inbox`, event parsing |
| `app/.../Notifier.kt` | Message and state notifications |
| `app/.../Receivers.kt` | Reply, reconnect and boot receivers |
| `app/src/debug/.../FakeSource.kt` | Scripted second network |

(`app/...` = `android/app/src/main/java/dev/quemachine/unifiedmessenger`)

---

### Task 1: Store version 2

**Files:**
- Create: `engine/store/02-inbox.sql`, `engine/store/testdata/00-v1.sql` (copy of today's `00-latest.sql`)
- Modify: `engine/store/00-latest.sql` (header `-- v0 -> v2: Latest schema`), `engine/store/store.go`, callers of `UpsertMessage`
- Test: `engine/store/store_test.go`

**Interfaces — Produces:**
```go
const NetworkMessenger = "messenger"
// Chat gains: Unread bool `json:"unread"`; Muted bool `json:"muted"` (never stored); Request bool `json:"request"`
func (s *Store) UpsertMessage(ctx context.Context, m Message) (inserted bool, err error)
func (s *Store) Chat(ctx context.Context, chatID string) (c Chat, found bool, err error)
func (s *Store) SetUnread(ctx context.Context, chatID string, unread bool) (changed bool, err error)
// MarkReadUpTo clears unread only if no incoming message is newer than messageID. An unknown messageID changes nothing.
func (s *Store) MarkReadUpTo(ctx context.Context, chatID, messageID string) (changed bool, err error)
func (s *Store) SetRequest(ctx context.Context, chatID string, request bool) error
func (s *Store) DeleteChat(ctx context.Context, chatID string) error // chat, messages, person link, orphan person
func (s *Store) Person(ctx context.Context, network, chatID string) (personID int64, found bool, err error)
```
`UpsertChat` also keeps people: a non-group chat gets its own person once; a group chat has none. `UpsertMessage`'s placeholder chat creates no person. `UpsertChat` never writes `unread` or `request`.

Schema added by `02-inbox.sql` (`-- v1 -> v2: Unread, requests and people`), and folded into `00-latest.sql`:
```sql
ALTER TABLE um_chat ADD COLUMN unread BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE um_chat ADD COLUMN request BOOLEAN NOT NULL DEFAULT false;
CREATE TABLE um_person (id INTEGER PRIMARY KEY);
CREATE TABLE um_person_chat (
	network   TEXT   NOT NULL,
	chat_id   TEXT   NOT NULL,
	person_id BIGINT NOT NULL REFERENCES um_person (id) ON DELETE CASCADE,
	PRIMARY KEY (network, chat_id)
);
INSERT INTO um_person (id) SELECT rowid FROM um_chat WHERE NOT is_group;
INSERT INTO um_person_chat (network, chat_id, person_id) SELECT 'messenger', id, rowid FROM um_chat WHERE NOT is_group;
```

- [ ] **Step 1: Write the failing tests**
  - `TestUpgradeFromVersion1KeepsChats`: build a v1 database from `testdata` with version table `um_version`, insert chats `dm` (not group), `grp` (group) and one message, `store.Open`; assert both chats and the message survive, `Unread` and `Request` false, `Person("messenger","dm")` found, `Person("messenger","grp")` not found.
  - `TestUpsertMessageSaysWhetherItIsNew`: first call `true`, same ID again `false`.
  - `TestMarkReadUpToKeepsNewerMessagesUnread`: incoming `a` (ts 1), `b` (ts 2), unread set; `MarkReadUpTo(a)` → `false`, still unread; `MarkReadUpTo(b)` → `true`; `MarkReadUpTo("nope")` → `false`.
  - `TestOwnNewerMessageDoesNotBlockReading`: incoming `a` (ts 1), own `b` (ts 2); `MarkReadUpTo(a)` → `true`.
  - `TestGroupHasNoPerson`, `TestDeleteChatRemovesEverything` (chat, messages, person all gone; another chat untouched).
- [ ] **Step 2:** `cd engine && go test ./store/` → FAIL (undefined methods).
- [ ] **Step 3: Implement.** Detect `inserted` with an `EXISTS` query inside the existing transaction.
- [ ] **Step 4:** `go vet ./... && go test ./...` → PASS.
- [ ] **Step 5: Commit** `feat: unread, request and person tables`

---

### Task 2: Which messages are unread and notify

**Files:**
- Modify: `engine/localmatrix/connector.go`, `engine/localmatrix/intent.go`
- Test: `engine/localmatrix/connector_test.go`

**Interfaces — Consumes:** Task 1. **Produces:** `localmatrix.Event` gains `Notify bool` (`json:"notify,omitempty"`) and type `read` (`ChatID` only). `func (c *Connector) ForgetRoom(ctx context.Context, roomID id.RoomID) error` removes the room's `um_mx_room` and `um_mx_state` rows.

Rules:

| Path | Unread and `Notify` |
|---|---|
| `intent.SendMessage`, new row, sender is not the owner, not an edit | yes |
| `BatchSend`, new row, not the owner, `req.Forward && req.SendNotification` | yes |
| Any other batch, edit, redaction, repeat delivery, own message | no |
| `intent.MarkRead` on the owner's double-puppet intent | `MarkReadUpTo`, emit `read` if changed |
| `intent.MarkRead` on any other intent | nothing |
| `BatchSend` with `req.MarkReadBy` = owner | `MarkReadUpTo(last event)`, emit `read` if changed |
| `syncChat` with bridge info present | `SetRequest(info.Channel.MessageRequest)` |

- [ ] **Step 1: Write the failing tests**, one per row, named `TestIncomingMessageNotifies`, `TestOwnAndEditedMessagesDoNotNotify`, `TestRedeliveryDoesNotNotify`, `TestOnlyANotifyingForwardBatchNotifies` (three batches: history, forward without notification, forward with), `TestOwnReceiptClearsUnread`, `TestAnotherPersonsReceiptClearsNothing`, `TestAReadBatchStaysRead`, `TestRequestFlagFollowsBridgeInfo` (send state with `MessageRequest: true`, then `false`), `TestForgetRoom`. Each asserts `store.Chat.Unread`/`Request` and the `Notify` flag of the emitted `message` events.
- [ ] **Step 2:** `go test ./localmatrix/` → FAIL.
- [ ] **Step 3: Implement.** `storeMessage` takes an extra `live bool` and decides from `live && inserted && sender != c.me`.
- [ ] **Step 4:** `go vet ./... && go test ./...` → PASS.
- [ ] **Step 5: Commit** `feat: track unread and mark which messages notify`

---

### Task 3: Mute, mark read and message requests in the engine

**Files:**
- Create: `engine/core/inbox.go`, `engine/core/inbox_test.go`
- Modify: `engine/core/engine.go` (`Chats`, `Send`, `MarkRead`), `engine/fakenet/fakenet.go`

**Interfaces — Produces:**
```go
var ErrRequest = errors.New("accept the request before replying")
var ErrNotRequest = errors.New("only a message request can be deleted here")
func (e *Engine) AcceptRequest(ctx context.Context, chatID string) error
func (e *Engine) DeleteRequest(ctx context.Context, chatID string) error
// fakenet
type ChatSpec struct{ Direct, Request bool; MutedUntil time.Time }
func (n *Network) AddChat(chatID string, spec ChatSpec)   // a ChatResync; calling again updates
func (n *Network) DeliverReadReceipt(chatID, msgID string) // the owner's, from another device
func (n *Network) FailRequests(err error)                  // accept and delete fail with it
func (n *Network) Accepted() []string                      // chat ids
func (n *Network) Deleted() []string
```
- `Chats` sets `Muted` from `user_portal.muted_until > now` joined to `portal.mxid` (one query on `e.db`). No record means not muted. Works while halted.
- `MarkRead` clears local unread first (emitting `read` if changed), even when halted or connecting, then sends the receipt as today. On a request it sends none and returns nil.
- `Send` returns `ErrRequest` on a request, storing nothing.
- `AcceptRequest` queues `event.BeeperAcceptMessageRequest`; `DeleteRequest` queues `event.BeeperDeleteChat`. The queue runs synchronously: an unsuccessful or still-queued result is an error. Delete then calls `Store.DeleteChat` and `ForgetRoom` and emits `chat`, because the bridge's own `DeleteRoom` is a no-op here. Failures already reach `haltIfSendWarning` through `OnSendError`.

- [ ] **Step 1: Write the failing tests**

```go
func TestARequestSendsNoReceiptAndRefusesReplies(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.AddChat("r1", fakenet.ChatSpec{Direct: true, Request: true})
	net.Deliver("r1", "m1", "eve", "hi")
	chat := onlyChat(t, e)
	require.True(t, chat.Request)
	require.NoError(t, e.MarkRead(ctx, chat.ID))
	require.Empty(t, net.ReadReceipts())
	require.False(t, onlyChat(t, e).Unread)
	_, err := e.Send(ctx, chat.ID, "who?")
	require.ErrorIs(t, err, ErrRequest)
	require.Empty(t, net.Sent())
}
```
  - `TestAcceptingARequestAllowsReplies`: `AcceptRequest` → `Accepted() == ["r1"]`, `Request` false, `Send` succeeds.
  - `TestAFailedAcceptStaysARequest`: `FailRequests(errors.New("offline"))` → error, still a request, not halted.
  - `TestAnAccountErrorOnAcceptHalts`: `FailRequests(httpclient.ErrCheckpointRequired)` → `Halted()` is `true, "checkpoint"`.
  - `TestDeletingARequestRemovesIt`: chat list empty, `Deleted() == ["r1"]`, then `net.Deliver("r1","m2",…)` after `AddChat` again → one chat, a request, with only `m2`.
  - `TestOnlyRequestsCanBeDeleted`: `ErrNotRequest` on an ordinary chat.
  - `TestMuteComesFromTheNetwork`: `MutedUntil: event.MutedForever` → `Muted`; `AddChat` again with `bridgev2.Unmuted` → not; a time 1 s ahead → `Muted`, then `Eventually` not.
  - `TestReadingElsewhereClearsUnread`: `Deliver`, `Unread` true, `DeliverReadReceipt`, false.
  - `TestOpeningClearsUnreadEvenWhenHalted`: halt via `net.SetState` as in `halt_test.go`; `MarkRead` returns `ErrHalted` and `Unread` is false.
  - `TestEachDirectChatHasAPerson`: `Direct: true` → `Person` found; a group → not.
- [ ] **Step 2:** `go test ./core/` → FAIL.
- [ ] **Step 3: Implement.** Fake `ChatSpec` maps to `ChatInfo{Name, Members, Type (DM when Direct), MessageRequest, UserLocal.MutedUntil}`.
- [ ] **Step 4:** `go vet ./... && go test ./...` → PASS.
- [ ] **Step 5: Commit** `feat: mute, read state and message requests`

---

### Task 4: Connect limit and reconnect

**Files:**
- Create: `engine/core/connects.go`, `engine/core/connects_test.go`
- Modify: `engine/core/engine.go` (`Config`), `engine/core/halt.go` (`start`, `Resume`), `engine/core/engine_test.go` (`open` sets `ConnectWindow: time.Millisecond`)

**Interfaces — Produces:**
```go
// Config gains: ConnectWindow time.Duration // zero means an hour
func (e *Engine) WaitingUntil() int64 // unix ms while waiting to connect, else 0
func (e *Engine) Reconnectable() bool // stopped only until restart
func (e *Engine) Reconnect() error    // one connect; ErrHalted after an account warning; nil if not stopped
```
- A connect is counted when `start` has at least one login, so open, `Reconnect` and `Resume` all count. A fresh login flow does not.
- Times are kept as unix ms lines in `DataDir/connects`, synced before connecting (as `writeHalt` does). 3 per window. An unreadable file counts as full. A time in the future counts as now.
- Over the limit, `start` emits `{type: "state", status: "waiting"}` and connects by timer inside the same goroutine, so `Started` stays open (`ErrStarting`) and `stopBridge` cancels the wait.
- `Reconnect` reuses `Resume`'s path without touching the halt file. Both take one restart mutex, and re-check under `mu` after stopping that no recorded halt replaced the temporary one.

- [ ] **Step 1: Write the failing tests** (window 3 s unless said)
  - `TestTheFourthConnectInAWindowWaits`: open without a login, `AddLogin`, close; open and close three times (`Connects() == 3`); open again → `WaitingUntil() > 0`, `Connects() == 3`, `Send` gives `ErrStarting`; `Eventually` `Connects() == 4` and `WaitingUntil() == 0`.
  - `TestClosingWhileWaitingConnectsNothing`.
  - `TestOpensWithoutALoginAreNotCounted`.
  - `TestADamagedCountWaits`: write `garbage` to `connects` → waits, `WaitingUntil() <= now+window`.
  - `TestAFutureTimeWaitsAtMostOneWindow`: write three times a day ahead → same bound.
  - `TestReconnectAfterATransportStop`: make the fake report `metaConnectError(httpclient.ErrRequestFailed.Error())`; `Reconnectable()`; `Reconnect()` → `Connects()` +1, not halted.
  - `TestNoReconnectAfterAnAccountWarning`: `ErrHalted`, `Connects()` unchanged, `Reconnectable()` false.
  - `TestTwoReconnectTapsConnectOnce`: two goroutines → `Connects()` +1.
- [ ] **Step 2:** `go test ./core/` → FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4:** `go vet ./... && go test -race ./...` → PASS.
- [ ] **Step 5: Commit** `feat: limit connects and allow one reconnect`

---

### Task 5: Sources in the app

**Files:**
- Modify: `engine/mobile/mobile.go`, `engine/mobile/mobile_test.go`, `app/.../{EngineApi,Models,EngineService,ChatListActivity,ThreadActivity,Screen}.kt`, `src/debug/.../FakeEngineApi.kt`, `androidTest/.../Support.kt`
- Create: `app/.../Source.kt`, `src/debug/.../FakeSource.kt`, `androidTest/.../InboxTest.kt`

**Interfaces — Consumes:** Tasks 3 and 4. **Produces:**

Go `Session` and Kotlin `EngineApi` gain: `AcceptRequest(chatID)`, `DeleteRequest(chatID)`, `Reconnect()`, `Reconnectable() bool`, `WaitingUntil() int64`.

```kotlin
data class ChatKey(val network: String, val id: String)
data class Chat(val key: ChatKey, val name: String, val preview: String, val lastActivityMS: Long,
    val isGroup: Boolean = false, val unread: Boolean = false, val muted: Boolean = false, val request: Boolean = false)
data class SourceState(val stopped: String = "", val reconnectable: Boolean = false, val waitingUntilMS: Long = 0)
data class SourceEvent(val type: String, val key: ChatKey, val messageID: String, val notify: Boolean, val status: String)
fun parseEvent(json: String): SourceEvent          // no "network" field means "messenger"

interface Source {
    val network: String
    val label: String
    fun chats(): List<Chat>
    fun messages(chatID: String, beforeMS: Long): List<Message>
    fun loadOlder(chatID: String): Boolean
    fun send(chatID: String, text: String): String   // the message's ID
    fun markRead(chatID: String)
    fun acceptRequest(chatID: String)
    fun deleteRequest(chatID: String)
    fun state(): SourceState
    fun reconnect()
}
class MessengerSource(api: EngineApi) : Source        // network "messenger", label "Messenger"; login stays on EngineApi
class Inbox(val sources: List<Source>) {
    fun source(network: String): Source
    fun chats(): Pair<List<Chat>, List<String>>       // newest first; a source that throws adds its message, the others still show
}
// Engine
var extraSources: List<((String) -> Unit) -> Source>  // factories, given the emit function; cleared by reset()
fun inbox(api: EngineApi): Inbox
```
`FakeSource(network: String = "fake", label: String = "Fake")` has `var emit`, `addChat(id, name, unread = false, muted = false, request = false, isGroup = false)`, `deliver(chatID, id, body, timestampMS, notify = true)` (sets unread), `readElsewhere(chatID)`, `var sendStatus = "sent"`, `var sendError: String?`, and lists `sent` (pairs of chat id and text), `markedRead`, `accepted`, `deleted`. `FakeEngineApi` gains the same flags and new methods, with `var reconnectable`, `var waitingUntil` and the count `reconnects`. `Support.kt`: `useFake(fake: FakeEngineApi, vararg others: FakeSource)` and `openEngine()`.

- [ ] **Step 1: Write the failing tests**
  - `mobile_test.go`: `TestChatsCarryUnreadMuteAndRequest` asserts the three JSON keys; `TestIncomingMessageEventSaysNotify`.
  - `InboxTest.mergesBothNetworksNewestFirst`: fake chats at 1000 and 3000, other source chat at 2000, same id `c1` in both → three rows in time order, keys distinct.
  - `InboxTest.aFailingSourceLeavesTheOthers`.
- [ ] **Step 2:** `go test ./mobile/` → FAIL; app test → does not compile.
- [ ] **Step 3: Implement.** Screens now take chats and messages from `Engine.inbox(api)`; `ThreadActivity.intent(context, key: ChatKey, name: String)`.
- [ ] **Step 4:** Go tests, `engine/build-aar.sh`, app tests → PASS (all existing tests too, `RealEngineTest` included).
- [ ] **Step 5: Commit** `feat: one source per network behind a merged inbox`

---

### Task 6: Inbox screen and request screen

**Files:**
- Create: `res/layout/chat_row.xml`, `androidTest/.../RequestTest.kt`
- Modify: `res/layout/{chat_list,thread,banner}.xml`, `app/.../{ChatListActivity,ThreadActivity,Screen}.kt`, `ChatListTest.kt`, `ThreadTest.kt`

**Interfaces — Produces:** ids `filter_all`, `filter_unread`, `filter_requests`, `connection` (state line), `reconnect`, `request_box`, `accept`, `delete_request`, row ids `name`, `preview`, `network`.

- Filters: All = not a request; Unread = unread and not a request; Requests = request. `Requests (2)` when there are any. Unread rows are bold. Every row shows its network label. The chosen filter survives leaving and returning.
- `Screen` takes its state from one source (`open val network = "messenger"`, `ThreadActivity` overrides it): banner `Stopped: <code>. Nothing more is sent to <label>.`. A halt of one network leaves the other's send box.
- Chat list: while `waitingUntilMS > 0`, `connection` reads `Messenger connects again at <HH:mm>. It connected 3 times in the last hour.`; `reconnect` (text `Reconnect`) shows when reconnectable.
- Thread of a request: no send box, no `markRead`; `request_box` with `Accept` and `Delete`. `Delete` asks first (`Delete this request? It is deleted on Messenger too.`, plus ` You will leave the group.` for a group), then closes the screen. A thread whose chat is gone closes itself.
- `markRead` is now called even when halted, and its error is ignored then, so local unread still clears.

- [ ] **Step 1: Write the failing tests**
  - `ChatListTest.filtersKeepRequestsApart`: one plain, one unread, one request → All shows the first two, Unread one, Requests one.
  - `ChatListTest.showsTheNetworkOfEachRow`, `ChatListTest.saysWhenItWillConnect`, `ChatListTest.offersReconnectOnlyWhenReconnectable` (click → `fake.reconnects == 1`).
  - `RequestTest.openingSendsNoReceiptAndOffersNoReply` (`send_box` gone, `markedRead` empty).
  - `RequestTest.acceptingBringsTheSendBox`; `RequestTest.deleteAsksFirst` (cancel → `deleted` empty; confirm → `["c1"]`).
  - `ThreadTest.aHaltedMessengerLeavesTheOtherNetworkUsable`.
- [ ] **Step 2:** app tests → FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4:** app tests → PASS.
- [ ] **Step 5:** Run the app on the emulator, screenshot the list and a request (`adb -s emulator-5554 exec-out screencap -p`), show the owner.
- [ ] **Step 6: Commit** `feat: filters, network labels and message requests`

---

### Task 7: Message notifications

**Files:**
- Create: `app/.../Notifier.kt`, `androidTest/.../NotificationTest.kt`
- Modify: `app/.../{EngineService,ThreadActivity}.kt` (`Engine` owns the Notifier and `onScreen`)

**Interfaces — Produces:**
```kotlin
fun chatUri(key: ChatKey): Uri          // um://chat/<network>/<id>, segments encoded
fun chatKey(uri: Uri?): ChatKey?
class Notifier(context: Context) {
    fun onEvent(event: SourceEvent)
    companion object { const val CHAT_NOTIFICATION = 2; const val SUMMARY = 3 }  // tag = chatUri, group "chats"
}
var Engine.onScreen: ChatKey?           // set in ThreadActivity onResume, cleared in onPause
```
- `Engine` creates the Notifier when it opens and passes it every event, screen or no screen.
- Posts only for `message` events with `notify`, unless the chat is muted, a request, or on screen. Channel `messages`, high importance. `Notification.MessagingStyle`, one per chat, lines kept in memory, with sender and text; the chat name as title for groups.
- After any event, cancels notifications (from `activeNotifications`, so they survive a restart) whose chat is no longer unread or no longer exists; cancels the summary with the last one.
- Tapping opens the thread (immutable `PendingIntent` with the chat URI as data). Loading chats and messages runs on `Engine.read`.

- [ ] **Step 1: Write the failing tests** (`cancelAll` before each)
  - `postsSenderAndText` (title, text, tag `um://chat/messenger/c1`).
  - `twoMessagesUpdateOneNotification`.
  - `mutedRequestAndSilentEventsPostNothing` (muted chat; request; `notify = false`).
  - `nothingForTheThreadOnScreen_thenOneAfterLeaving`.
  - `readingElsewhereRemovesIt`; `openingTheThreadRemovesIt`.
  - `chatUriRoundTripsARoomID` with `!ab:cd/ef:local`.
- [ ] **Step 2:** app tests → FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4:** app tests → PASS.
- [ ] **Step 5: Commit** `feat: message notifications`

---

### Task 8: Reply from the notification

**Files:**
- Create: `app/.../Receivers.kt`
- Modify: `app/.../Notifier.kt`, `AndroidManifest.xml`, `NotificationTest.kt`

**Interfaces — Consumes:** Task 7. **Produces:** `ReplyReceiver` (not exported); `RemoteInput` key `reply`; `Notifier.replyFailed(key: ChatKey, text: String, why: String)`.

- The action's `PendingIntent` is a mutable broadcast, explicit to `ReplyReceiver`, data `chatUri(key)`: the data makes it unique to the chat, and the receiver takes the target only from it.
- The receiver: send once on that source, read the message's status; `sent` → `markRead` and cancel (a reply reads the chat, as opening it does); `failed` → `Not sent: <text>`; anything else → `May not have been sent: <text>`; an exception → `Not sent (<reason>): <text>`. The notification stays, and nothing is retried. `goAsync`, finished when done or after 8 s.

- [ ] **Step 1: Write the failing tests.** Reply by filling `RemoteInput.addResultsToIntent` into the posted action's `actionIntent.send(context, 0, intent)`.
  - `replyGoesToTheNetworkItWasPostedFor`: chat `c1` on both; reply on the other's → `other.sent == [("c1","ok")]`, `fake.sent` empty, its notification gone, Messenger's still there.
  - `aFailedReplySaysSoAndKeepsTheText` (`sendStatus = "failed"`).
  - `aReplyWhileStillConnectingIsNotRetried` (`sendError = "still connecting"` → text shown, `sent` empty after 2 s).
- [ ] **Step 2:** app tests → FAIL.
- [ ] **Step 3: Implement.** Android 15+ may hold a replied-to notification against `cancel`; if the first test shows it, update the notification with the reply line before cancelling.
- [ ] **Step 4:** app tests → PASS.
- [ ] **Step 5: Commit** `feat: reply from the notification`

---

### Task 9: Staying connected

**Files:**
- Modify: `app/.../{EngineService,Notifier,Receivers,ChatListActivity}.kt`, `res/layout/chat_list.xml`, `AndroidManifest.xml`, `NotificationTest.kt`, `NOTES.md`

**Interfaces — Consumes:** `Source.state()`, `Source.reconnect()`. **Produces:** `ReconnectReceiver`, `BootReceiver`, id `allow_background`, `Notifier.STATE_NOTIFICATION = 4`.

- The service returns `START_STICKY`. `BootReceiver` (`BOOT_COMPLETED`, `MY_PACKAGE_REPLACED`; permission `RECEIVE_BOOT_COMPLETED`) starts it.
- `allow_background` (`Allow running in the background`) shows while the app is not exempt from battery optimisation and opens `ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`. A button, not an automatic dialog.
- On `state` events and once after opening: reconnectable → notification `Messenger stopped, tap to reconnect`, tap → `ReconnectReceiver` → one `reconnect()`; other stop → `Messenger stopped: <code>. Check the account.`, tap opens the list, no retry (this second one is not in the spec: without it a warning silently ends notifications); running → cancelled.

- [ ] **Step 1: Write the failing tests:** `aTemporaryStopOffersOneReconnect` (fire the content intent → `fake.reconnects == 1`), `anAccountWarningOffersNoReconnect`, `theServiceIsSticky` (`onStartCommand` result), `bootReceiverIsRegisteredForBoot` (`PackageManager.queryBroadcastReceivers`).
- [ ] **Step 2:** app tests → FAIL.
- [ ] **Step 3: Implement.**
- [ ] **Step 4:** app tests → PASS.
- [ ] **Step 5: Emulator checks** (debug build, no login, all `-s emulator-5554`):
  - `adb shell run-as dev.quemachine.unifiedmessenger kill -9 "$(adb shell pidof dev.quemachine.unifiedmessenger)"`; within 1 minute `pidof` prints a new pid.
  - `adb reboot`, `adb wait-for-device`; after boot `pidof` prints a pid without opening the app.
- [ ] **Step 6:** Record both results in `NOTES.md` under a `## Milestone 2` heading. Not checked here: whether /e/OS keeps the service alive overnight.
- [ ] **Step 7: Commit** `feat: stay connected across kill and reboot`
