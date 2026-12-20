# Android app review: origin/main 0499d7a

Worktree: `/home/sool/unified-messenger/.claude/worktrees/review-main`, app at `android/app/src/{main,androidTest,debug}`.
Read-only. Nothing built or run. Method: read the code (Kotlin sources, manifest, layouts, test support and a sample of tests), then lenses of code-review, simplify/deslop, security-review, better-accessibility and codebase-design.

Paths below are relative to `android/app/src/main/java/dev/quemachine/unifiedmessenger/` unless they start with `res/`, `androidTest/` or `debug/`.
"VERIFIED" means I read the quoted lines and the failure follows from them. "SUSPECTED" means a plausible failure that needs a device or a Go-side check.
"may change under 4+6" marks code in Source/EngineApi/Engine, which another agent is refactoring.

Totals: critical 0, important 9, minor 24 (items 10-34; item 13 only points back at 3), nit 9 (items 35-43).

I found nothing critical. The exported surface is small and sound: only `ChatListActivity` (launcher) and `ShareActivity` are exported. The FileProvider is not exported and exposes only `engine/media/`. Receivers and services are not exported. `allowBackup=false` is set and the data-extraction rules exclude everything. The share path refuses non-`content:` URIs and the app's own provider (`Outgoing.kt:114`, `ShareActivity.kt:208`). The reply path re-checks the target in the engine. The computer-login socket checks the peer uid.

---

## IMPORTANT

### 1. BackupActivity shows a dialog and updates UI on a destroyed activity, and loses its `busy` state on rotation
- Where: `BackupActivity.kt:41` (`private var busy`), `:258-296` (`restoreAll`), `:226-235` (`backUpNow`). No `isDestroyed` check anywhere in the file (grep: none).
- Claim: `restoreAll` runs `Engine.call(this, …)` and, when the engine answers "needs confirm", does `AlertDialog.Builder(this)…show()` (`:282`) from the callback. `BackupActivity` has no `configChanges` and does no lifecycle guard.
- Failure scenario A: the phone already has chats, so the owner taps "Restore from this folder". While the engine works, the owner rotates the screen or presses Back. The callback then calls `show()` on a finished or destroyed activity and throws `WindowManager.BadTokenException`. That crashes the app, and the half-finished restore is invisible to the owner.
- Failure scenario B: `busy` is an activity field. After rotation the new instance has `busy=false`, so "Restore" and "Back up now" are enabled again while the first operation still runs. A second tap starts a concurrent `backupRestore` on the same engines (`Engine.call` uses a cached pool). `Backup.runNow` is serialised by `lock`, but restore is not.
- Verified: yes. Lines `:262-266` and `:279-290`:
  `Engine.call(this, { api -> … }) { result -> result.fold({ … }, { e -> if (e.message?.startsWith(BackupNeedsConfirm) == true) { busy(false); AlertDialog.Builder(this)…show()`
- Fix: guard callbacks with `if (isDestroyed) return`. Better, hold the in-flight state in a process-level object, as `Share` and `Fetches` already do, so the screen re-attaches to it. The restore result should not depend on the activity living.
- Test first (androidTest, `BackupScreenTest`): start a restore whose fake `backupRestore` blocks on a latch and then throws the needs-confirm error. Call `scenario.recreate()` and release the latch. Assert there is no crash and that the "Restore" button is disabled until the call ends.

### 2. Notifications carry message text with no lock-screen privacy
- Where: `Notifier.kt` `builder()` at `:548`, `render()` at `:500`, `OrganiseNotifier` in `Organising.kt`. `grep -rn "setVisibility\|VISIBILITY_\|publicVersion"` over `main/` returns nothing.
- Claim: every message notification is a `MessagingStyle` with the full text and sender name. It sets neither `VISIBILITY_PRIVATE` nor a `publicVersion`, and the channels set no `lockscreenVisibility`.
- Failure scenario: on a phone with a secure lock screen and the "show all content" default, a message is readable by anyone who sees the locked phone. The same holds for the scheduled-message notices, which put the chat name in the title (`Organising.kt:336`). The app is a privacy tool, and it ships a long-lived reply action.
- Verified: yes, by the absence of the calls above and by `style.addMessage(line.body, …)` at `Notifier.kt:497`.
- Fix: `setVisibility(Notification.VISIBILITY_PRIVATE)` plus `setPublicVersion(...)` ("New message", no text) on the message, reply-failure and scheduled-notice notifications. Optionally add a setting for it. Also set `setLocalOnly(true)` so messages are not bridged to a watch.
- Test first (`NotificationTest`): post a message and assert `notification.visibility == VISIBILITY_PRIVATE`, that `publicVersion` is non-null, and that its text does not contain the body.

### 3. One single-thread `reads` executor can be blocked by a slow network call and stall all notifications and refreshes
- Where: `EngineService.kt:104` (`private val reads = Executors.newSingleThreadExecutor()`), used by `Screen.startLoad` (`Screen.kt:81`), `Notifier.onEvent` and `checkStops` (`Notifier.kt`, via `Engine.read`).
- Claim: the comment says calls that wait for the network are kept off this thread. But `Source.messages()` for Telegram does blocking TDLib calls. `TelegramSource.kt:262` is `page.map { tgMessage(it, nameOf(it), …) }`, and `nameOf` (`:944-955`) does `session.td.call(getUser …)`. `TdClient.call` waits up to 30 s (`TdTransport.kt:38`, `timeoutMS = 30_000`).
- Failure scenario: TDLib is reconnecting. A Telegram thread is opened or a Telegram message arrives, and `Notifier.look` (`:358-380`) runs `messages()` for it. One unknown sender blocks for up to 30 s, and a page with several unknown senders blocks for 30 s each. Every other `Engine.read` is queued behind it: the Messenger "Stopped" banner, notifications for WhatsApp and Messenger, and every screen refresh. The owner sees the whole app frozen on stale data and no notifications arrive.
- Verified: partly. The code path and timeout are read. Whether TDLib actually blocks that long (offline, unknown user) is SUSPECTED. May change under 4+6.
- Fix: never block the shared reader on a network wait. Either resolve unknown senders on the `helper` thread and return "" immediately (the next event fills the name in), or give each network its own reader. Do the same for `history`.
- Test first (`TelegramSourceTest`): make `getUser` hang on a latch. Assert `messages()` returns within about 1 s with an empty sender name, and that a second `Engine.read` runs meanwhile.

### 4. A failed send puts the draft back into the old activity, so the typed message is lost after rotation
- Where: `ThreadActivity.kt:171-205` (send listener) and `:199` (`if (input.text.isEmpty()) input.setText(text)`), also `:224` (schedule).
- Claim: the text is cleared at once (`input.text.clear()`, `:176`) and the failure callback restores it into the captured `input` and into `this.replyTo`/`this.editing`. After a configuration change the callback holds the destroyed instance's views.
- Failure scenario: the network is down, so the owner taps Send. A send to Telegram can take up to 15 s (`sendWaitMS`). The owner rotates the phone, or the system recreates the activity (font or dark-mode change). The error returns, `input` is the old, detached `EditText`, and the new activity's box is empty. The message text is gone with no error visible, because `showError` also hits the old views.
- Verified: yes, by structure; the lambda captures `input`, a local of the old `onCreate`.
- Fix: keep unsent text in a process-level holder keyed by chat, as `Notifier.unsentText` does for notifications. Or do not clear the box until the engine accepts the message, with a "sending" state.
- Test first (`ThreadTest`): fake `send` blocks on a latch and then throws. Type "hello", tap Send, call `scenario.recreate()`, release the latch. Assert the text is back in the new activity's box and the error is shown.

### 5. Accessibility: the "reply on" chip hides which network a reply goes to
- Where: `res/layout/thread.xml:124` (`android:contentDescription="Reply on"` on the `target` Button), text set in `ThreadActivity.kt:590` (`showTarget`).
- Claim: the visible label changes between "WhatsApp", "Telegram, Anna" and similar. The static `contentDescription` overrides it for TalkBack.
- Failure scenario: with TalkBack the owner hears "Reply on, button" no matter which network is chosen. The owner cannot tell whether a message goes to WhatsApp or Telegram, which is the one decision this screen exists to make. Voice Access ("tap WhatsApp") also fails.
- Verified: yes (layout line plus `showTarget`).
- Fix: drop the static description and set the text to "Reply on WhatsApp". Or set `contentDescription` in `showTarget`. The same rule applies to `mic` (`:141`, visible "Mic" against description "Record a voice message") and `attach` (`:116`, "+" against "Attach"): the accessible name must contain the visible label.
- Test first (Espresso `ThreadTest`): `onView(withId(R.id.target)).check(matches(withContentDescription(containsString("Fake"))))`, or use `AccessibilityChecks.enable()` on the thread screen.

### 6. Accessibility: older messages load only through a touch pull, so TalkBack and Switch Access users cannot reach them
- Where: `ThreadActivity.kt:967-977` (`loadOlderOnPullAtTop`, an `OnTouchListener` on ACTION_UP with `!canScrollVertically(-1)`).
- Claim: the only trigger for `loadOlder()` is a drag-down gesture on the list.
- Failure scenario: a TalkBack, Switch Access or keyboard user sees "Beginning of history" never appear and cannot read anything older than the first page. A scroll by accessibility action never triggers the touch listener.
- Verified: yes; there is no other call site for `loadOlder()`.
- Fix: add a "Load older messages" button (or list header item) that is visible when `!atStart`, and call `loadOlder()` from it too. A scroll listener that loads at the top would also work.
- Test first: a screen test that `onView(withText("Load older messages")).perform(click())` calls the fake's `loadOlder`.

### 7. Receivers: unbounded `goAsync` and unguarded foreground-service starts
- Where: `Organising.kt:264-296` (`ScheduledActionReceiver`) and `:174-180` (`DueAlarmReceiver`); contrast `Receivers.kt:26-40` and `:64-74`, which both set an 8 s give-up (`GIVE_UP_MS`).
- Claim A: `ScheduledActionReceiver` calls `sendScheduledNow` over the network inside `goAsync()` and calls `pending.finish()` only when the call returns. `DueAlarmReceiver` does the same with `DueWork.run`. Neither has the 8 s timeout the other two receivers have.
- Failure scenario A: tap "Send now" on a late-message notification while the network hangs. The receiver is held until the system's broadcast timeout and may ANR the process.
- Claim B: `DueAlarmReceiver` calls `context.startForegroundService(...)` at `:177` with no try/catch. When the exact-alarm permission is missing (API 31-32 with SCHEDULE_EXACT_ALARM revoked, so `armAlarm` used `setAndAllowWhileIdle`), the receiver is not on the background-start allow-list.
- Failure scenario B: `ForegroundServiceStartNotAllowedException` is thrown inside `onReceive` and the app crashes at the time a reminder is due.
- Verified: A yes (code read). B SUSPECTED (platform behaviour; needs a device on API 31-32).
- Fix: put the `GIVE_UP_MS` give-up into one shared helper for all `goAsync` receivers (see nit 29). Wrap `startForegroundService` in `runCatching`, and do `DueWork.run` without the service if it fails.
- Test first: `ScheduledTest`: a fake `sendScheduledNow` that never returns. Assert the receiver's `PendingResult` is finished within about 9 s.

### 8. `EngineApi` has no-op defaults, and the 1,114-line fake re-implements the Go engine, so tests can pass against behaviour the engine does not have
- Where: `EngineApi.kt:72-79` (`linkChat`, `unlinkChat`, `networkChanged` default to `{}`), `:120-126` (`searchAll` returns "[]", `pin`/`snooze`/`unsnooze` default to no-ops, `organiseState` has a canned answer), `:157-170` (scheduling defaults, `runDue`). Fake: `debug/.../FakeEngineApi.kt` (1,114 lines) re-implements `people()`, folder rules (`FolderState.takes`), linking, suggestions, reply targets and scheduling.
- Claim: a method added to the interface with a default compiles in the real engine and in the fake without anyone writing it in the fake. The fake also encodes its own version of the engine's rules (who is a person, which folder takes a row). Contract tests exist only for folders (`FolderContractTest`, which runs the same checks on the real engine and the fake), backup (`BackupRealEngineTest`) and a smoke test (`RealEngineTest`).
- Failure scenario: someone changes `Registry.buildRows` or the snooze or pin ordering in Go. All screen tests (`ChatListTest`, `OneThreadTest`, `PersonThreadTest`, `SearchOrganiseScreenTest`) keep passing against the fake's old behaviour while the phone shows something else. A fake that forgets `pin()` silently passes tests that assert nothing was pinned.
- Verified: yes (read both files and the test list). Whether a drift exists today is SUSPECTED. May change under 4+6.
- Fix: (a) remove the defaults from the interface; give `RealEngine` the real implementations and give the fake explicit ones (a `TODO()`/`error("not faked")` for what it does not fake). (b) Extend the `FolderContract` pattern to people/linking, organise (pin/snooze) and scheduling, so the same assertions run on `RealEngine` and `FakeEngineApi`.
- Test first: a contract class `OrganiseContract { abstract fun open(): EngineApi }` with `pinnedRowsComeFirst`, `snoozeEndsAndWakesTheRow`, `linkingTwoChatsMakesOneRow`, run on both.

### 9. About 96 sleeps in tests, many of them "assert that nothing happened" after a fixed delay
- Where: `androidTest/` (`grep -rn "sleep"` gives 96 sites). Examples: `TelegramNotificationTest.kt:363` (`SystemClock.sleep(2000)` then `assertEquals(listOf(true), online())`), `OneThreadTest.kt:57,444,460,481,492,501,509,519,544,560` (500 to 1000 ms sleeps after `manager.cancelAll()`), `ReactionNotificationTest.kt:31`, `ShareTest.kt:88` (`settles() = sleep(700)`), `TelegramSourceTest.kt:145,159,297…` (200-300 ms), `WhatsAppInboxTest.kt:196` (1800 ms).
- Claim: two kinds. (1) "Let `cancelAll()` settle": a fixed sleep on a system service whose delay depends on the emulator's load. (2) "Prove a negative": sleep N ms, then assert that nothing was posted or sent. (2) passes when the code under test is slow, so it proves nothing about a slow machine, and it always costs the full delay.
- Failure scenario: on a loaded emulator, while other agents also use the CPU, a positive `eventually { }` (15 s deadline, 50 ms poll, `Support.kt:37-47`) rides through, but a "nothing was posted" check reads the notification list before the Notifier's own 250 ms pacing (`UPDATE_GAP_MS`) has run, and passes for the wrong reason. Conversely a `Thread.sleep(300)` before reading `source.chats()` fails when TDLib's fake worker is late.
- Verified: yes for the count and the pattern; the flake is SUSPECTED.
- Fix: replace "sleep then assert nothing" with an observable barrier. Give the fake and the Notifier an idle signal (for example `Engine.idle()` that returns when the `reads` executor and `main` handler queue are empty), and use `eventually`-style polling for the positive state. For `cancelAll()` poll until `activeNotifications` is empty (the `eventually` right before it in `ReactionNotificationTest` already does; the following sleep is redundant).
- Test first: an `idle()` barrier with a test of its own, then migrate `OneThreadTest` (the biggest offender, 13 sleeps).

---

## MINOR

### 10. `Engine.emit` posts to the main thread without a guard around the parse
- `EngineService.kt:94-99`: the snapshot update is wrapped in `runCatching`, but the `main.post { notifier?.onEvent(parseEvent(payload)); listeners.forEach { it(payload) } }` that follows is not. `parseEvent` calls `getString("type")`, which throws on a payload without it. A listener that throws (`Screen`'s `onEvent` calls `JSONObject(it)` and then screen code) stops the remaining listeners and crashes the app on the main thread.
- VERIFIED. Fix: parse once, `runCatching` per listener. Test: emit `{}` and assert the app survives and the other listeners still run.

### 11. Every event invalidates the snapshot, including `progress` and `send_status`
- `EngineService.kt:94`: `snapshot.changed(parseEvent(payload).key.network)` for every event, while `Notifier.onEvent` returns early for exactly those two types ("None of these can change what a notification says", `Notifier.kt:~118`).
- A download emits a stream of `progress` events, each dropping the network's cached chat list, so the next reader re-reads the network and the `Snapshot` saving described in `NotifierPacingTest` is lost while a file downloads.
- VERIFIED (code); impact SUSPECTED. Fix: skip `changed()` for `progress`. Test: `InboxSnapshotTest` with a `progress` event asserts `chatsCalls` stays 1.

### 12. `Snapshot.chats` calls `tell` (a call into the Go engine) while holding `of.state`
- `Snapshot.kt:457-463` (the cached branch) runs `runCatching { tell(kept.chats) }` inside `synchronized(of.state)`, while `changed()` (`:435`) takes the same lock from the engine's callback thread. The miss branch (`:472`) calls `tell` outside the lock.
- If the engine's `networkChanged` ever waits on a lock the emitting goroutine holds, the two threads deadlock. SUSPECTED, not reproducible from Kotlin alone. Fix: compute the decision under the lock, then call `tell` outside it, as the miss branch does. Test: a `tell` that blocks until a concurrent `changed()` returns (with a 2 s timeout).

### 13. The single `reads` executor is also the only path for `checkStops`, so a stopped-network banner can lag behind a slow read
- Same cause as #3. Listed separately because `Notifier.checkStops` (`Notifier.kt:~160`) is the only way the "stopped" notification appears and is the one the owner needs most when something is wrong. See #3 for the fix.

### 14. Notification lines for media-only messages may be empty
- `Notifier.kt:497` adds `line.body` as-is. `MessageAdapter` hides the body when it is empty or equals the file name (`ThreadActivity.kt` `body` handling: `message.body.isEmpty() || message.body == message.media.name`), which shows that `body` can be empty for a photo. Reactions already fall back to `media?.name` (`reactionText`).
- A photo-only message may notify as a blank line. SUSPECTED for Messenger and WhatsApp (Telegram sets a label at `TelegramModel.kt:139`). Fix: `body.ifEmpty { media?.let(::mediaLabel) }`. Test: deliver a message with `media` and an empty body and assert the notification text is "Photo".

### 15. `Notifier` calls `NotificationManager.activeNotifications` on the main thread, several times per event
- `Notifier.kt:168, 250, 272, 294, 450, 565`. Each call is a binder round trip that returns every notification of the app with its extras. `flush()` does it for every post, and `shown()` for every `render`, `replyFailed`, `replySent`. With 30 chats and a burst of events (catch-up after reconnect) the main thread does 30 or more of these in a row.
- VERIFIED (code); jank SUSPECTED. Fix: keep a `postedTags` set in the Notifier that tracks its own posts and cancels, and ask the system once, in `removeRead` for "an earlier process posted".

### 16. `ChatListActivity.onCreate` repeats one-time work on every recreation
- `ChatListActivity.kt:160` (`Backup.schedule(this)`), `:165-169` (`requestPermissions(POST_NOTIFICATIONS)`), `:170` (`startForegroundService`).
- A rotation or a theme change re-asks for the notification permission each time until the owner picks "don't ask again", and re-calls the service start. `startForegroundService` from a recreated activity that is not in the foreground (a recreation while the app is in the background) can throw on API 31+.
- VERIFIED (code). Fix: do the one-time work only when `state == null`, and wrap `startForegroundService` in `runCatching`.

### 17. Hardcoded claim in the connection banner
- `ChatListActivity.kt:227`: `text = "Messenger connects again at $time. It connected 3 times in the last hour."`. The "3" is a literal, not read from the engine.
- If the engine's limit changes, or the wait has another cause, the screen says something false. It also formats the time with `Locale.US` `HH:mm`, unlike the rest of the app (`Locale.getDefault()`).
- VERIFIED. Fix: show the time only, or expose the count from `waitingUntil()`.

### 18. `MediaRows` keeps the activity alive after the screen is left, for owner-tapped downloads
- `MediaView.kt` `Fetches.jobs` (a process-wide map) holds `Job.by: MediaRows`, which holds `activity: Activity`. `close()` cancels only `auto` jobs (`filter { it.auto && it.by === this }`); an owner-tapped download is deliberately left running.
- A large tapped download keeps the destroyed `ThreadActivity` and its views (the 8 MB `LruCache` is evicted in `close()`, but the view tree is not released) until the download ends. Fix: store the application context and a callback holder in the job, not the `MediaRows`.
- VERIFIED (code). Test: LeakCanary or a `WeakReference` test after `scenario.close()` with a gated `fetch`.

### 19. Dialogs are not dismissed when the activity goes away
- Every `AlertDialog.Builder(this)…show()` in `ThreadActivity.kt` (about 12 sites), `ChatListActivity.kt:309`, `ScheduledActivity.kt:90/99` and `BackupActivity.kt:238`; only `ShareActivity` keeps `confirming` and dismisses it in `onDestroy` (`:298`).
- Rotating with a dialog open logs "Window leaked" and loses the dialog. The message menu (reply, copy, edit, unsend) and the "unlink" confirmation vanish on rotation and the owner has to long-press again. Minor because nothing is lost for good.
- Fix: a small `Dialogs` holder per activity that dismisses in `onDestroy`, or `DialogFragment` if a dependency is acceptable. SUSPECTED for the leak message, VERIFIED for the missing dismissal.

### 20. `BackupJobService` runs unstoppable work on a bare thread
- `BackupJob.kt:145-157`: `onStartJob` starts `thread { Backup.runNow(this); Backup.checkStale(this); jobFinished(params, false) }` and `onStopJob` returns `false` without interrupting it. `runNow` waits up to 30 minutes (`:77`).
- When the system stops the job (charger removed) the work continues in a process that is no longer guaranteed to run, and `jobFinished` is called for a job the system already ended. If `runNow` throws outside its `runCatching` (for example `Uri.parse` or `folderFactory` raising `SecurityException` for a revoked tree permission, `:62`), the exception is uncaught on a `thread {}` and kills the process.
- VERIFIED (code). Fix: wrap the thread body in `try/catch(Throwable)` that calls `settings.failed(...)`, and return a cancel flag from `onStopJob`.

### 21. `Backup.runNow` times out after 30 minutes but leaves the engine call running
- `BackupJob.kt:66-80`: after `done.await(30, MINUTES)` the run reports "did not finish" and releases `lock`, while the `Engine.call` is still going. The next scheduled run takes the lock and starts a second `backupRun` on the same folder while the first still writes pieces.
- SUSPECTED (needs a 30-minute run). Fix: pass a cancel flag into the engine call, or keep an `AtomicBoolean running` and refuse a second run.

### 22. `SafFolder.put` lists the folder three times per file
- `SafFolder.kt:311-326`: `documents.children()` (a `ContentResolver.query`) is called at `:313`, again at `:320`, and in `list()`, once per piece. With many pieces a run does O(n) full folder queries, each O(n) on a cloud provider.
- VERIFIED (code); slowness SUSPECTED. Fix: list once per run, keep the map, update it as files are created. Test: a `MemoryDocuments` that counts `children()` calls; assert at most one per `put` batch.

### 23. TDLib receive loop can die silently and never restart
- `TdTransport.kt:194-217` (`Hub.loop`): on any `Throwable` from `receive` it sets `thread = null` and returns. Existing wires stay registered, but a new thread starts only when `add()` is called for a new client, so a transient failure leaves every live Telegram session deaf until the process restarts. Every update is also parsed twice (`JSONObject(text)` for the id, then again in `JsonTransport.receive`).
- VERIFIED (code). Fix: loop with a bounded retry and back-off instead of returning; pass the parsed `JSONObject` instead of re-parsing. Test: a fake `receive` that throws once then returns normally; assert updates still arrive.

### 24. A closed Telegram client may never see its `closed` update
- `TdTransport.kt:232-239`: `Wire.close()` sends `{"@type":"close"}` and removes the wire at once. The hub thread then exits when no wire is left (`:198-201`) and `receive` is never called again, so TDLib's shutdown messages are not read.
- On a re-login in the same process (`TelegramSource.restart`) the old client may still hold the database lock when the new one opens. SUSPECTED. Fix: keep reading until the `authorizationStateClosed` update for that client id arrives, then remove the wire.

### 25. `ComputerLogin` leaks a Timer thread when closed without starting
- `ComputerLogin.kt:40` (`private val timer = Timer("um-login", true)` in the constructor) and `:56-60` (`close()` calls `stopListening()`, which returns early when `server == null` before `timer.cancel()`). `LoginActivity.showCode` closes a login whose `start()` threw (`LoginActivity.kt` `catch (e: IOException) { login.close() … }`).
- Each such attempt leaves one daemon thread. Small, and bounded by user taps. VERIFIED. Fix: create the timer in `start()`, or cancel it in `close()` unconditionally.

### 26. No `FLAG_SECURE` on screens that show secrets
- `BackupActivity` (passphrase fields), `LoginActivity.showCode` (the computer-login code), `WhatsAppLoginActivity.showCode` (the link code), and the Telegram login screen (SMS code and 2FA password). `grep FLAG_SECURE` gives nothing.
- The recents thumbnail and screenshots (and screen-recording apps) show the code and the typed password dots. On an unlocked phone a recents peek reveals a still-valid WhatsApp link code. Minor, because the codes are short-lived and the password fields are masked. Fix: `window.addFlags(FLAG_SECURE)` on those four screens. Test: assert the flag in each `ActivityScenario`.

### 27. Hand-built dialogs and login screens use pixel, not dp, sizes
- `ThreadActivity.kt:632,644` (`setPadding(12, 8, 12, 8)` on the reaction `TextView`s), `:` message-menu box `setPadding(24, 24, 24, 8)`, `LoginActivity.kt` and `WhatsAppLoginActivity.kt` (`setPadding(32, 32, 32, 32)`). `BackupActivity` does it right with a `dp()` helper.
- On a 3x-density phone `12px` is 4 dp, so the reaction emoji are about 36 by 32 dp and well under the 48 dp minimum target, and TalkBack does not announce them as buttons (plain `TextView` with a click listener). Fix: `dp()` everywhere, `minWidth/minHeight = 48dp`, `Button` or `setAccessibilityDelegate` with `ACTION_CLICK`/`Button` role.
- VERIFIED (code).

### 28. Accessibility: status and error text is silent, and a few labels are noise
- `res/layout/banner.xml` (`halt`, `connection`, `error`) and the dynamic status in `BackupActivity` (`status`) have no `android:accessibilityLiveRegion` (`grep liveRegion res` returns nothing). A send that fails, "Stopped: …" and "Backing up..." are not announced.
- `res/layout/chat_row.xml:20` (`contentDescription="Profile picture"`) is read on every row that has a picture; use `importantForAccessibility="no"` since the name is next to it.
- `ChatListActivity.showFiltered` dims unselected filter buttons with `alpha = 0.5f` (`:397`), which will fail 4.5:1 text contrast on most themes. Use a selected state (`isSelected` is already set) and a background instead.
- Message long-press (`view.setOnLongClickListener { menu(message) }`) is the only way to reach reply, copy, edit, unsend. TalkBack exposes long-click, but without a label ("Message actions") the owner may not find it. Set `setAccessibilityDelegate` with a custom action named "Message actions".
- VERIFIED (code).

### 29. Duplicated `goAsync` boilerplate in three receivers
- `Receivers.kt:26-35` and `:64-73` repeat the same `finished`/`Runnable`/`postDelayed(GIVE_UP_MS)` block; `Organising.kt:176,268` need it and do not have it (see #7). One helper `fun BroadcastReceiver.async(work: ((() -> Unit)) -> Unit)` fixes #7 and removes about 20 lines. (simplify)

### 30. `ShareActivity.onBackPressed` is probably dead on target SDK 37
- `ShareActivity.kt:309-312`: `override fun onBackPressed()` returns while sending. `build.gradle.kts` sets `targetSdk = 37`, and the manifest does not set `enableOnBackInvokedCallback`.
- For apps targeting API 36 and up, the platform enables predictive back by default and no longer calls `onBackPressed`. Back then finishes the screen during `SENDING`. The send continues (the `Share` object is process-level), but the "Sent" toast and the failure message are lost, and `Share.all` keeps the entry. SUSPECTED (platform behaviour, not verified on a device).
- Fix: register an `OnBackInvokedCallback` (`onBackInvokedDispatcher.registerOnBackInvokedCallback(PRIORITY_DEFAULT) { if (phase != SENDING) finish() }`). Test: `ShareTest` with `pressBack()` during a gated send.

### 31. `Engine.addWhatsApp`/`addInstagram` create the new source without telling it the foreground state
- `EngineService.kt:165` and `:176`: `others = others + factory(application)(emit)`. `api()` applies the current `foreground` state to the sources it makes (`:149`), but these two do not.
- Today only `TelegramSource` overrides `foreground()`, and it is not added at run time, so there is no visible effect. A latent trap for the first source that does something with it. Also both hold the `Engine` monitor (`@Synchronized`) while an engine opens, which blocks every `Engine.inbox()` on other threads meanwhile. VERIFIED (code). May change under 4+6.

### 32. Gaps in the test architecture beyond sleeps
- (a) No `src/test`: all tests are instrumented. Pure logic that needs no device (`Snapshot` with its injectable clock, `ChatThread` paging, `SnoozeTimes`, `MessageActions`, the parsers in `Models.kt`, `safeFileName`, `instagramLink`) runs only on an emulator. `MessageActionsPureTest` is named "Pure" and lives in `androidTest/`. Move them to JVM tests (`org.json:json` as a `testImplementation`): seconds, not minutes, and no emulator contention.
- (b) Hooks are global mutable statics with no single reset: `TimePick.picker`, `DueWork.arm/disarm`, `Backup.folderFactory/clock/extras`, `LoginActivity.allowSender`, `ThreadActivity.startLink`, `Share.stallMS/totalBytes`, the `Sending` set and the `Share` map. `Engine.reset()` resets none of them. Each test restores its own, sometimes only in the happy path (`InstagramInboxTest.kt:53/175`, `LoginScreenTest.kt:100-104`), so one failing test can change every test after it in the process.
- (c) Tests use the app's real data dir and real notification shade (`LogTest` writes `Engine.dataDir(context)/engine.log`; `manager.cancelAll()` is called in many tests). Run on a phone with the real app logged in, they would delete its notifications. They are safe only on a dedicated emulator.
- (d) Tests that exercise a fake with a fake: `PicturesTest` uses `FakeSource.pictures`; `NotifierPacingTest` counts the fake's `chatsCalls`. Valid for the Kotlin logic, but they prove nothing about the Go side (see #8).
- Fix for (b): one `TestHooks.resetAll()` in `Engine.reset()`'s caller (`useFake`). Test: a test class that deliberately leaves one hook set and asserts the next class sees defaults.

### 33. The `Source`/`EngineApi` surface is duplicated three times and leaks its implementations
- `MessengerSource` (`Source.kt:~158`), `WhatsAppSource` (`WhatsApp.kt:~35`) and `InstagramSource` (`Instagram.kt:30-67`) are about 25 near-identical one-line delegations each; the three differ in `label`, `voice`, `groupNotice`, `maxFileBytes`.
- `Source` itself has default bodies that downcast to an implementation: `(this as? EngineBacked)?.api?.let { … }` in `searchMessages`, `schedule`, `scheduled`, `runDue`, `scheduledNotices`, `nextDueMS`, `schedules`. `ChatListActivity.load` (`:185-209`) also filters `inbox.sources` for `WhatsAppSource`, `TelegramSource` and `InstagramSource`. The interface does not say which sources can schedule, and the screen knows every concrete class.
- A single `EngineBackedSource(api, network, label, voice, groupNotice, maxFileBytes)` replaces the three classes; capabilities (`schedules`, `searchesMessages`) become properties of the source, not a downcast. This is the area of 4+6: **may change under 4+6**; listed so that the reviewer of 4+6 can check it was done.

### 34. Duplicate key-wrapping code
- `KeyStore.kt` (`DatabaseKey`) and `BackupKey.kt` repeat `wrapper()`, `newWrapper()`, the GCM transform and the atomic-move write line for line (about 40 duplicated lines), differing in alias and in `REPLACE_EXISTING`. Note the difference: `DatabaseKey.load` moves with `ATOMIC_MOVE` only, so a leftover `.new` from a crash before the move is overwritten on retry (the `FileOutputStream` truncates), which is correct; `BackupKey.save` also replaces an existing file, which `DatabaseKey` never needs.
- Extract `KeystoreWrap(alias)` with `wrap(bytes)` and `unwrap(bytes)`. (deslop)

---

## NIT

35. `ThreadActivity.kt:33-34`: two KDoc blocks stacked on `ThreadState` (`/** chat is null once it is gone. */ /** [complete] means … */`); the first is discarded by the doc tool. Merge them.
36. `AndroidManifest.xml`: no `android:icon`, so the launcher shows the system default; `android:label` is a literal. `android:supportsRtl` is not declared while `thread.xml:37-38` uses `paddingLeft/Right`.
37. `AndroidManifest.xml:12,18`: `USE_EXACT_ALARM` and `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` are restricted on Google Play (alarm/calendar apps and exemption review). Fine for a sideloaded personal app; the build would be refused by Play. `build.gradle.kts` also has no `isMinifyEnabled` for release.
38. `EngineService` notification (`EngineService.kt:257-260`) has no `setContentIntent` and no Stop action, so tapping it does nothing and there is no way to stop the connection short of force-stop. It also has no `setOngoing`/category.
39. `Engine.pendingWhatsApp` and `Engine.waitingWhatsApp` (`EngineService.kt:67,70`) are public mutable collections that `WhatsAppLoginActivity` writes to directly. Keep them private behind `pendingFor/setPending` as `pendingSteps` is.
40. `Inbox.source()` (`Source.kt`) is `sources.first { … }`, so a notification for a removed account fails with "Collection contains no element matching the predicate" (shown to the owner by `ReplyReceiver` as "Not sent (…)"). Throw `IllegalStateException("No such network: $network")`. `Inbox.pin/snooze/unsnooze` use `registry!!`.
41. `ThreadActivity.onCreate` (`:` `intent.getStringExtra(NETWORK)!!`) crashes on an intent without extras. Not exported, so only an internal bug could trigger it; `finish()` on a missing extra is cheaper than a crash report.
42. `LogActivity.tail` (`:34-39`) can cut a UTF-8 sequence at the start of the 100 KB window and shows a replacement character; skip to the first newline after the seek.
43. `Source.kt` KDoc says "Calls block; none belongs on the main thread" and `WhatsAppSource.label` calls `api.accountName()` (a Go call) on every access (`WhatsApp.kt:~38`). Fine today (all callers are on background threads), but a `label` read on the main thread is a trap. Cache it or make it a `suspend`-free `fun label()`.

---

## What I checked and found sound (no finding)

- Exported surface and intent handling: only the launcher and `ShareActivity` are exported; `ShareActivity` copies content at once, refuses non-`content:` URIs and its own provider (including authority spellings with user info), caps item count and text length, and sends nothing before an explicit confirm dialog that shows what will be sent.
- FileProvider: `res/xml/file_paths.xml` exposes `engine/media/` only; media is handed out under `safeFileName(...)`. `ACTION_VIEW`/`SEND` carry `FLAG_GRANT_READ_URI_PERMISSION` only.
- Reply from a notification: target comes from the notification's own PendingIntent URI; the engine re-checks it (`checkReplyTarget`); the PendingIntent is mutable only where RemoteInput needs it and is explicit. All other PendingIntents are `FLAG_IMMUTABLE`.
- Logging: no `Log.*` of message content (the one `Log.w` at `Organising.kt:151` logs the exception class only). Backup errors are reduced to a class name (`BackupJob.kt:84`).
- Keys: database and backup keys are wrapped by the Android Keystore (AES-GCM); `DatabaseKey.load` refuses to make a second key when a database exists.
- WebView: `allowFileAccess=false`, `allowContentAccess=false`, non-http schemes refused, cookies wiped on every exit path.
- Lifecycle: `Screen` listens in `onResume`/`onPause`, drops loads for a destroyed activity, and coalesces bursts of events; `Share`, `Sending` and `Fetches` are deliberately process-level so rotation does not restart them.
