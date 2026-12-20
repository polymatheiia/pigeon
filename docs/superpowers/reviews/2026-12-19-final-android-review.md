# Android final review: branch `ui-build`, head 9a66dc7

Read-only. Nothing built or run (no gradle, adb or emulator). Method: read the code and the 2026-12-18 review, then re-checked each old item against the current files with grep and reads. Lenses used: code-review, security-review, codebase-design, simplify and deslop, applied by hand.

Paths are relative to `android/app/src/main/java/dev/quemachine/unifiedmessenger/` unless they start with `androidTest/`, `debug/`, `res/` or `AndroidManifest.xml`.
VERIFIED = I read the lines and the failure follows. SUSPECTED = needs a device or the Go side.

Totals: critical 1, important 5, minor 12, nit 6. Of the 43 old items: 6 fixed, 4 partly fixed, 28 still open, 5 not re-checked (listed in section A).

---

## A. Status of the 2026-12-18 review (`2026-12-18-android-review.md`)

| # | Item | Status | Evidence now |
|---|------|--------|--------------|
| 1 | BackupActivity dialog on a dead window, `busy` lost on rotation | FIXED | `BackupActivity.kt:28-70` `BackupWork` holds `busy` and `note`; `:194-199` dismisses `confirming`; `:333-342` no screen means a note instead of a dialog. Residual: see M1 (a throw in `runNow` still kills the process). |
| 2 | Lock-screen privacy of notifications | OPEN | No `setVisibility`, `setPublicVersion`, `lockscreenVisibility` anywhere in `main/`. See C1. |
| 3 | One `reads` thread blocked by a network wait | OPEN | `EngineService.kt:104` is still `newSingleThreadExecutor`; `TelegramSource.kt:950-958` `nameOf` still calls `session.td.call(getUser)` (30 s, `TdTransport.kt:38`). New cause added: search runs on it (I3). |
| 4 | Failed send puts the draft in the old activity | OPEN | `ThreadActivity.kt:171-205` and `:224-230` still capture `input`. See I2. |
| 5 | "Reply on" chip hides the network | FIXED | Open-questions stage 4 says the description follows the chip; not re-run. |
| 6 | Older messages only through a touch pull | FIXED | `ThreadActivity.kt:150` `load_older` button calls `loadOlder()`. |
| 7 | Receivers: unbounded `goAsync`, unguarded FGS start | OPEN | `Organising.kt:174-180` and `:264-290` have no give-up and no `runCatching`; only `Receivers.kt:13,35,73` do. See I4. |
| 8 | No-op defaults in `EngineApi`, fake re-implements the engine | PARTLY | Contract suites now exist (`EngineContractTest`, `SourceContractTest`, `FolderContractTest`), and the fakes were corrected (engine-source open questions, drifts 1-7). Defaults remain: `EngineApi.kt:72-79`, `:120-126`, `:157-170` (`linkChat`, `networkChanged`, `pin`, `snooze`, `cancelScheduled {}`, `runDue {}`, `searchAll = "[]"`). The Go contract and the Kotlin contract are two copies kept in step by hand (engine-source open question 1). |
| 9 | About 96 sleeps in tests | OPEN, worse | 98 `sleep` sites now (`grep -rn sleep androidTest`); 26 of them are `sleep(300)`, 18 `sleep(500)`, 14 `sleep(1000)`. See I5. |
| 10 | `Engine.emit` unguarded parse and listeners | OPEN | `EngineService.kt:92-98`. See M2. |
| 11 | `progress` events invalidate the snapshot | OPEN | `EngineService.kt:94` still calls `snapshot.changed` for every event type. |
| 12 | `tell` called under `of.state` | OPEN | `Snapshot.kt:52-60`: `runCatching { tell(kept.chats) }` inside `synchronized(of.state)`. |
| 13 | `checkStops` shares `reads` | OPEN | Same cause as 3 (`Notifier.kt:162`). |
| 14 | Empty line for media-only message | NOT RE-CHECKED | `Notifier.kt:~480` still `style.addMessage(line.body, ...)`; no change seen. |
| 15 | `activeNotifications` on the main thread | OPEN | 7 call sites in `Notifier.kt`/`Organising.kt`. |
| 16 | One-time work repeated on every `onCreate` | OPEN | `ChatListActivity.kt:162` `Backup.schedule`, `:179` `AppIcons.sync`, `:186-190` permission request and `startForegroundService`. |
| 17 | Hardcoded "connected 3 times" | OPEN | `ChatListActivity.kt:256`; also `Locale.US` at `:255` and `:310`. Stage 5 open questions list it as untouched. |
| 18 | `MediaRows` keeps the activity alive | OPEN | `MediaView.kt` `Job.by: MediaRows`, `MediaRows(activity: Activity)` (`:114`), `Fetches.jobs` is process-wide. |
| 19 | Dialogs not dismissed on destroy | OPEN except Backup | About 12 dialog sites in `ThreadActivity.kt` (`:521-939`), `ChatListActivity.kt:344,367`, `FolderEditor.kt:207,278`; only `BackupActivity` and `ShareActivity` dismiss. |
| 20 | `BackupJobService` bare thread | OPEN | `BackupJob.kt:153-157` no try/catch, `onStopJob` returns false. |
| 21 | `runNow` timeout leaves the call running | OPEN | `BackupJob.kt:77`. |
| 22 | `SafFolder.put` lists three times | NOT RE-CHECKED | |
| 23 | TDLib receive loop dies silently | OPEN | `TdTransport.kt:203-207` sets `thread = null` and returns on any `Throwable`. |
| 24 | Closed client never reads its `closed` | OPEN | `TdTransport.kt:232-239`. |
| 25 | `ComputerLogin` Timer leak | OPEN | `ComputerLogin.kt:40,56-60`. |
| 26 | No `FLAG_SECURE` | OPEN | grep gives nothing. |
| 27 | px sizes in Kotlin-built screens | FIXED | Stage 5 moved them to tokens and `Ui`. |
| 28 | Silent status text, noisy labels | PARTLY | Banners and settings are live regions (`SettingsActivity.kt:156`, `FolderEditor.kt:241`, stage 5 banners); the `alpha = 0.5f` dimming is gone. `res/layout/chat_row.xml:15` and `suggestion_row.xml:25,48` still say "Profile picture". Message long-press has no named action (not re-checked). |
| 29 | Duplicated `goAsync` block | OPEN | `Receivers.kt:26-35` and `:64-73`. |
| 30 | `onBackPressed` dead on target 37 | OPEN | `ShareActivity.kt:309`; no `OnBackInvokedCallback`, no `enableOnBackInvokedCallback`. |
| 31 | `addWhatsApp`/`addInstagram` skip foreground state | OPEN | `EngineService.kt:165,176` area, unchanged. |
| 32 | Test architecture gaps | PARTLY | `CleanSlate` resets look prefs, picture, icon and five system settings. Hooks are still not reset (I5). No `src/test` (a); real notification shade still used (c). |
| 33 | `Source`/`EngineApi` duplicated three times | FIXED | `EngineSource.kt` replaces the three classes; `Searchable`/`Schedulable` are capabilities. Downcasts remain (section C). |
| 34 | Duplicate key wrapping | NOT RE-CHECKED | |
| 35-43 | Nits | 36, 38, 39 OPEN (no `android:icon`/`supportsRtl`; `EngineService` notification has no content intent, `EngineService.kt:257-260`; `pendingWhatsApp` still public); 35, 37, 40-43 NOT RE-CHECKED. |

---

## B. Findings

### CRITICAL

#### C1. Message text is readable on the lock screen (old item 2, still open)
- Where: `Notifier.kt:128-142` (channels), `:487-513` (`render`: `style.addMessage(line.body, ...)`), `:549-551` (`builder`), `:535-546` (`replyAction`); `Organising.kt:193-194` (channels `REMINDERS`, `SCHEDULED`, chat name in the title).
- Failure scenario: the phone is locked on a table. Any message from any network shows sender and full text, and the Reply action takes input without unlocking on the default setup. The app's reason to exist is privacy, and the first review flagged this a day ago.
- Fix: in `builder()` call `setVisibility(Notification.VISIBILITY_PRIVATE)` and `setPublicVersion(Notification.Builder(context, channel).setSmallIcon(...).setContentTitle("New message").build())`; same in `OrganiseNotifier`. Set `channel.lockscreenVisibility = Notification.VISIBILITY_PRIVATE` on all five channels. Add `setLocalOnly(true)` (no watch bridging). On API 31+ call `Notification.Action.Builder.setAuthenticationRequired(true)` on the reply action. Offer a setting only if the owner wants the old behaviour.
- Test first (`NotificationTest`): post a message; assert `visibility == VISIBILITY_PRIVATE`, `publicVersion != null`, public text does not contain the body, and the action `isAuthenticationRequired`.

### IMPORTANT

#### I1. A damaged or foreign backup entry can crash every screen at start, forever
- Where: `AppSettings.kt:98-110` (`import`: copies any key whose JSON type is Int, Boolean or String, without checking the type the getter expects) against `:54-55` (`prefs.getInt(TEXT, ...)`), `:37`, `:47`, `:59`, `:72`, `:77` (`getInt` with no guard). Called on every screen start from `Look.kt:23` (`Look.wrap` -> `AppSettings(base).theme/.textPercent` in `ThemedActivity.attachBaseContext`).
- Claim in the class doc ("Every getter returns a usable value even if the stored one is damaged or came from a backup") holds only for the enum getters, which sit inside `runCatching`. The Int getters throw `ClassCastException` if the stored value is a String.
- Failure scenario: a restore brings `"text":"130"` (a String; a different build, a hand edit, or a future version that changed the type). `import` stores it. From then on `Look.wrap` throws in `attachBaseContext` of every `ThemedActivity`: the app crashes on launch, and the only way out is "Clear data", which deletes the engine database and the logins. The backup is authenticated, so only the owner's own data can do this, but a version skew is enough.
- Fix: in `import`, accept a key only if it is in a whitelist with its type (`TEXT`:Int, `ACCENT`:Int, ...; `NET+network`:Int) and drop the rest; wrap the Int getters in `runCatching { ... }.getOrDefault(default)` like `enumOf`.
- Test first (`AppSettingsTest`): `import(mapOf("look" to """{"text":"x","accent":"y","net_telegram":"z"}"""))`, then read every property and assert the defaults.

#### I2. A failed send or schedule loses the typed text on rotation (old item 4)
- Where: `ThreadActivity.kt:171-205` (the send lambda clears the box at `:176` and restores into the captured `input` at `:199`, plus `this.replyTo`/`this.editing`), `:224-230` (schedule).
- Failure scenario: the network is down, the owner taps Send (a Telegram send waits up to 15 s), rotates or changes font size. The error arrives for the destroyed instance; the new activity's box is empty and `showError` hits old views. The text is gone, with no visible error.
- Fix: keep unsent drafts in a process-level map keyed by `Slot` (as `Notifier.unsentText` does for notifications), written on clear and restored in `onCreate`; or do not clear the box until the engine accepts the message and show a "Sending" state.
- Test first (`ThreadTest`): fake `send` blocks on a latch then throws; type, tap Send, `scenario.recreate()`, release; assert the text is in the new box and the error is shown.

#### I3. A slow network lookup freezes notifications, banners and every refresh; search now uses the same thread
- Where: `EngineService.kt:104` (`reads` single thread). Users: `Screen.kt:81`, `Notifier.kt:154,162`, and `ChatListActivity.kt:428` (`Engine.read` for `Inbox.search`, new since the first review's count). Blockers: `TelegramSource.kt:950-958` (`nameOf` -> `td.call(getUser)`, up to 30 s per unknown sender, `TdTransport.kt:38`), and Telegram `searchMessages`.
- Failure scenario: Telegram is reconnecting. The owner types in the search box, or a message from an unknown sender arrives. One 30 s wait holds `reads`; the "Stopped" banner, WhatsApp and Messenger notifications and every screen load queue behind it.
- Verified: code paths and timeout. Actual TDLib wait SUSPECTED.
- Fix: run search on `calls` (it needs no ordering); resolve unknown Telegram sender names off `reads` (return "" and let the next event fill it), or give each network its own reader.
- Test first (`TelegramSourceTest`): `getUser` hangs on a latch; assert `messages()` returns in about 1 s with an empty name and a second `Engine.read` completes meanwhile.

#### I4. `DueAlarmReceiver` and `ScheduledActionReceiver` can ANR or crash (old item 7)
- Where: `Organising.kt:174-180` (`startForegroundService` unguarded, `DueWork.run` with no give-up), `:264-290` (`goAsync`, `pending.finish()` only when the network call returns).
- Failure scenario A: tap "Send now" on a late-message notification while the network hangs; the receiver is held until the system kills the process. Scenario B (SUSPECTED, API 31-32 without exact-alarm permission, so `armAlarm` used `setAndAllowWhileIdle`): `ForegroundServiceStartNotAllowedException` inside `onReceive` crashes at the moment a reminder is due.
- Fix: one helper `BroadcastReceiver.async(work)` with the 8 s give-up (also removes the duplicate in `Receivers.kt:26-35,64-73`); `runCatching` around `startForegroundService`, and run `DueWork.run` anyway.
- Test first (`ScheduledTest`): a `sendScheduledNow` that never returns; assert `PendingResult.finish` within about 9 s.

#### I5. Tests: leaked hooks, a tautological oracle and 98 sleeps
Three separate problems, ranked together because they decide whether the green runs mean anything.
- Leaked hooks. `androidTest/.../BackupRunTest.kt:36-44` `tearDown` sets `Backup.extras = { emptyMap() }` (not `Backup.defaultExtras`) and never restores `Backup.folderFactory`; `BackupLookTest.kt:21-38` restores `extras` but not `folderFactory` or `clock`. Every later test in the process then runs with an in-memory folder and, after `BackupRunTest`, no look settings in a backup. `CleanSlate` does not reset any of these. The same pattern: `TimePick.picker`, `DueWork.arm` restored in `@After` bodies that a failing test may skip (`ScheduledTest.kt:47-57`, `SearchOrganiseScreenTest.kt:41-45`).
  Fix: one `TestHooks.resetAll()` called from `useFake` and from `CleanSlate.testStarted` that restores `Backup.*`, `TimePick.picker`, `DueWork.arm/disarm`, `Share.*`, `BackupWork.reset()`.
- Tautological oracle. `ThreadLayoutTest.kt:55-56,76,86-90` compares what the screen drew with `LookChoices.resolved(...)` and `Backgrounds.colour(...)`, the same functions the screen calls. A wrong palette passes. Compare with literal ARGB values for one fixed accent (the palette tests already pin the generator), or assert contrast on pixels read from a screenshot of the row.
- Weak assertion. `ThreadMotionTest.kt:67-78` (`aMessageThatArrivesMovesInAndAnOpeningThreadDoesNot`) only asserts that the row ends at alpha 1 and translation 0, which an unanimated row also satisfies. Assert the start (`alpha < 1` or `translationY > 0` right after `deliver`, read on the main thread before the first frame), or drop the test, since `arrivingStartsHiddenAndLowerAndEndsAtRest` covers the unit.
- Sleeps. 98 `sleep` sites (`OneThreadTest` 12, `TelegramSourceTest` 11, `WhatsAppLoginTest` 7, `TelegramAuthTest` 7). The "nothing happened" ones prove nothing on a slow emulator. Fix as in old item 9: an `Engine.idle()` barrier (reads executor and main queue empty) plus polling `eventually` for positives. Do not add new ones; the count rose from 96 to 98 during the UI stages.

### MINOR

#### M1. A throw in `Backup.runNow` kills the process (old items 20 and 21)
- `BackupActivity.kt:281-286` and `BackupJob.kt:153-157` run `Backup.runNow` on a bare `thread {}` with no catch. `runNow` can throw before its own `runCatching`: `folderFactory(...)` (`SecurityException` for a revoked tree permission, `BackupJob.kt:62`), `JSONObject(extras(app))` with a bad extra. The process dies; `BackupJobService` never calls `jobFinished`.
- Also `onStopJob` returns false and the work keeps running; after `await(30, MINUTES)` the engine call keeps running while `lock` is released (`:77`).
- Fix: `try { ... } catch (t: Throwable) { settings.failed(t.javaClass.simpleName); note = ... } finally { jobFinished }`; a `running` flag so a second run is refused.

#### M2. `Engine.emit` is unguarded on the main thread (old item 10)
- `EngineService.kt:92-98`: `parseEvent(payload)` is called a second time inside `main.post` without `runCatching`, and `listeners.forEach { it(payload) }` stops at the first listener that throws (`Screen.kt:21` does `JSONObject(it)`). One bad payload crashes the app and silences the remaining screens.
- Fix: parse once outside, `runCatching` per listener. Same change lets `snapshot.changed` skip `progress` (old item 11).

#### M3. A picture background is decoded on the main thread at every resume
- `ThreadActivity.kt:243-260` (`refreshLook` returns early only when `!picture`, so with a picture it always runs `applyLook`), `:260` `BackgroundPicture.load(this, PICTURE_EDGE)` (`BackgroundPicture.kt:50-58`, up to 1600 px JPEG). Each return from the camera, picker, settings or the keyboard-less resume decodes on the UI thread (a visible hitch on a mid-range phone). Also `SettingsActivity.kt:446` does it on every `showBackground`.
- Fix: decode on `Engine.call`/a thread, cache the `Bitmap` in a static `LruCache` keyed by file `lastModified`, skip when unchanged.

#### M4. No `FLAG_SECURE` on screens that show secrets (old item 26)
- `LoginActivity` (computer-login code), `WhatsAppLoginActivity` (link code), `TelegramLoginActivity` (SMS code, 2FA), `BackupActivity` (passphrase), `LogActivity`. Recents and screenshots show them. Fix: `window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)` in a `SecureActivity` base or per screen; test the flag per `ActivityScenario`.

#### M5. Dialogs are not dismissed when the activity goes away (old item 19)
- `ThreadActivity.kt:521-939` (about 12), `ChatListActivity.kt:344,367`, `FolderEditor.kt:207,278`. Rotation with the message menu open logs a leaked window and drops the dialog. `Ui.showThemed()` (`Ui.kt:203-218`) is the one place every dialog passes through: have it return a dialog registered in `ThemedActivity` (`private val dialogs = mutableListOf<Dialog>()`, dismissed in `onDestroy`). That fixes all sites at once.
- Related: `ChatListActivity.kt:344` and `:367` use `android.app.AlertDialog.Builder` and need to be checked that they end in `showThemed()`.

#### M6. Long dialog lists are painted once; rows made later are not
- `Ui.kt:203-218`: the list is repainted once after the first layout (`done = true`). A `ListView` that scrolls creates more row views (only as many as fit are made first); those get the platform colours. In a dark override on a light system theme the text and checkmarks of later rows can be unreadable. Fix: paint in a `setAdapter` wrapper or an `OnHierarchyChangeListener` on the `ListView`, or use a themed `ArrayAdapter` for the dialog lists.

#### M7. `Ui.palette` and `LookChoices.resolved` are recomputed per row
- `Linking.kt:99-125` (suggestion and link rows call `Ui.palette(context)` and `Ui.restyle` in `getView`), `NewChatActivity.kt:259`, `ScheduledActivity.kt:29`. With network colours on, `resolved` runs `checkNetwork` four times, each generating two palettes and `Backgrounds.offered`. On scroll this is O(rows x 8 palette generations) on the UI thread. Fix: build the palette once per adapter (as `ListLook.of` does for the chat list) and refresh it in `onResume`.

#### M8. `ChatListActivity.onCreate` repeats one-time work (old item 16)
- `ChatListActivity.kt:162,179,186-190`: `Backup.schedule`, `AppIcons.sync`, the permission request and `startForegroundService` run again on every rotation or theme change. `startForegroundService` can throw `ForegroundServiceStartNotAllowedException` when the recreation happens in the background (API 31+). Fix: do them only when `state == null`, wrap the service start in `runCatching`.

#### M9. `MediaRows` pins the activity (old item 18)
- `MediaView.kt:114` `MediaRows(activity: Activity)`, `Job.by: MediaRows`, `Fetches.jobs` static. A tapped download keeps the destroyed thread and its view tree until it ends. Fix: give `Job` an application context and a callback holder cleared in `close()`.

#### M10. `supportsRtl` is not declared, so all RTL work is dead code
- `AndroidManifest.xml:23-27`: `android:supportsRtl` defaults to false. The stage 4 corner mirroring (`ThreadViews.kt:61-65`), `setPaddingRelative` and `layoutDirection` checks never see RTL, and `res/layout/thread.xml:38-39` still uses `paddingLeft/Right`. The RTL tests cover `Bubbles.radii` as a function only (stage 4 open questions say so). Fix: `android:supportsRtl="true"`, `paddingStart/End`, and one screen test under `forceRtl`.

#### M11. Hardcoded claim and wrong locale in the connection banner (old item 17)
- `ChatListActivity.kt:255-256`: "It connected 3 times in the last hour." is a literal; `Locale.US` HH:mm at `:255` and `:310`. Show only the time, with `DateFormat.getTimeFormat(context)`.

#### M12. Backup extras restore: partial lifetime of the passphrase
- `BackupActivity.kt:349-358` (`askToMerge`) and the callback at `:321-345` keep the passphrase `String` in a dialog listener and in the engine callback; the doc says "not kept" (`BackupActivity.kt:68`). It cannot be zeroed (a `String`). Low risk (process memory), but say so in the doc, or pass a `CharArray` and fill it after the call.

### NIT

- N1. `Ui.kt:117-129` `choice()` calls `keep(button)` twice and `filled()` sets the tag to FILLED in between; the first `keep` is dead. `Ui.kt:131` `floor` shadows the name with a local `floor`.
- N2. Duplicated code: the dark-mode test appears five times (`Ui.kt:27`, `ChatListViews.kt:26`, `ThreadViews.kt:45`, `SettingsActivity.kt:36`, `Look.kt:16` by construction) and the mark-letter expression three times (`ChatRows.kt:62,69`, `ThreadViews.kt:172`). Use `Ui.dark` and one `LookChoices.markLetter(network, label)`.
- N3. `ChatListActivity` is `exported="true"` with no intent filter (`AndroidManifest.xml:21-23`); only the launcher aliases need it. Set it to false (the aliases keep their own `exported`). No data is exposed either way.
- N4. `AndroidManifest.xml:23-27`: the `<application>` has no `android:icon`; Settings and recents use the system default. The four aliases do have icons.
- N5. `CleanSlate.kt:25-28`: a fresh emulator returns `null` for an unset `font_scale` and the animation scales; the check treats `null` as dirty except for the `0` default, so the first test on a fresh image logs a false "dirty" line and writes `1.0`. Run costs five `settings get` shell calls per test, about 4000 for 813 tests. Treat `null` as normal for every key, or read the scales through `Settings.Global` in-process.
- N6. `AppIcons.apply` (`AppIcons.kt:17-23`) with `DONT_KILL_APP` can still make some launchers drop the shortcut (stage 2 open questions, decision 6): fine, but `ChatListActivity` runs `sync` on every create (`:179`); gate it on `settings.icon` having changed since the last sync.

---

## C. Architecture notes (EngineSource / EngineApi split, new UI code)

What is good:
- `EngineSource` plus `Searchable`/`Schedulable` replaces three 25-method copies and removes the `(this as? EngineBacked)` downcasts in `Source` defaults. `EngineConfig` is one small data class. Keep.
- `BackupWork` is the right shape for state that outlives a screen: main-thread-only, a nullable screen reference, the end of an action needs no screen. The rotation test (`BackupScreenTest.kt:180-226`) covers it.
- `Ui`, `ThemedActivity.onContentChanged` restyle and `LookChoices` keep colour decisions in one place and tested numerically.

What still leaks:
- Downcasts. `Engine.callFor` (`EngineService.kt:~205`), `Engine.waitWhatsApp` and `Backup.engines` (`BackupJob.kt:46-48`) do `source as EngineSource` and use `.api`; `ChatListActivity.load` uses `filterIsInstance<TelegramSource>`. The interface does not say which sources have an engine or a backup scope. Give `Source` a `val engine: EngineNetwork?` (or a `Backed` capability like `Searchable`) and delete the casts.
- `EngineNetwork` bundles `EngineScheduling` and `EngineBackup` with defaults that throw or silently do nothing, so a source that forgets a method fails at run time, not at compile time (old item 8). Remove the defaults from `EngineRegistry`/`EngineScheduling`; the fakes implement what they use and `error("not faked")` the rest.
- `Screen.load(api: EngineApi, ...)` still gives every screen the whole engine (engine-source open questions).
- `Engine` is a 200-line object mixing session lifetime, thread pools, listener fan-out, foreground tracking and source registration, and it uses `@Synchronized` on `api()`/`inbox()` while `api()` opens the database (`EngineService.kt:132-155`). A caller on the main thread that hits `Engine.inbox` during first open blocks the UI (none found today; all callers are in background lambdas). Cheap guard: `check(Looper.myLooper() != Looper.getMainLooper())` in `inbox`.
- Backup restore only covers engines that exist on the phone (`Backup.engines`). The backup open questions say a WhatsApp scope is "restored when the account's engine is added, not before"; I found no code that does that (grep for `restoreExtras`/`backupRestore` shows only `BackupActivity.restoreAll`). SUSPECTED gap: on a new phone, WhatsApp and Instagram scopes in the folder are not restored until someone writes that path. Not verified against the Go side.

## D. Exported surface and permissions (re-checked)

- Exported: the four launcher aliases, `ChatListActivity` (N3) and `ShareActivity` (SEND, SEND_MULTIPLE, `*/*`). Everything else has no filter and no `exported`, so it is not exported. `ShareActivity` behaviour was judged sound in the first review; unchanged here.
- FileProvider is not exported, `grantUriPermissions=true`, paths limited to `engine/media/` (unchanged).
- `BackupJobService` requires `BIND_JOB_SERVICE`; receivers are not exported. The reply `PendingIntent` is `FLAG_MUTABLE` with an explicit component and a fixed data URI, which is the minimum the platform needs for `RemoteInput`.
- `allowBackup=false` and the extraction rules exclude every domain.
- `USE_EXACT_ALARM` and `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` would be refused by Play review; fine for sideloading (old nit 37).
- `BootReceiver` starts a `specialUse` foreground service from `BOOT_COMPLETED` and `MY_PACKAGE_REPLACED`: both are on the platform's allow-list.

## E. Docs and owner questions touched by this review

- `ui-build-open-questions.md` stage 5 says item 19 "is done only for BackupActivity's merge dialog": confirmed, M5 gives the one-place fix.
- The flake triage there is a hypothesis (no failure reproduced). The hook leaks in I5 are a second, concrete candidate for order-dependent failures that `CleanSlate` does not see.
- Owner decision needed on C1: private by default with a setting to show text, or always private.
