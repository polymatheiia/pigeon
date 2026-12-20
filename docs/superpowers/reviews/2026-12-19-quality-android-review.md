# Android quality review: branch `quality`, head 3c3195c (2026-12-19)

Read-only. No Gradle, emulator or edits. Method: read code and tests with grep and targeted reads; checked each earlier review item against the current files. Lenses: code-review, security-review, simplify, deslop, codebase-design, better-accessibility, better-layout, better-interface (skills loaded; applied by hand to the sampled files, not to all 38k lines; the code-review skill's output was Go-only and is left to the Go report). VERIFIED = lines read and failure follows; SUSPECTED = needs a device. Paths are under `android/app/src/` (main code in `main/java/dev/quemachine/unifiedmessenger/`, tests in `androidTest/java/dev/quemachine/unifiedmessenger/`).

Totals: critical 0, important 6, minor 11, nit 6.

## Security lens result
No new exploitable issue found. Checked: lock-screen privacy (`LockScreen.kt:20-40` private channel, public version, `setLocalOnly`; fixed), `FLAG_SECURE` (`Look.kt:181`, fixed), receivers not exported, `AppSettings.import` now type-checked per schema (`AppSettings.kt:112-130`, fixed), `ChatListActivity` not exported, `supportsRtl` and `android:icon` present. Residual: the backup key and passphrase are Strings (documented at `BackupActivity.kt:67`). Importing `lockScreenText=true` from a backup turns message text on the lock screen on a new phone without asking (`AppSettings.kt` schema, `restoreExtras`); only the owner's own authenticated backup can do it, so minor (m9).

---

## IMPORTANT

### I1. A scope that is "owed" after restore is restored with `confirm=true` on any later engine creation, with no age limit and possibly over live data
- Where: `BackupJob.kt:62-79` (`restoreOwed`: `backupRestoreWithKey(folder, key, network, true)`), `EngineService.kt:139,158,170,180-186` (`restoreOwed` runs on `calls` as soon as the engine is made, i.e. before the owner has finished linking), `BackupSettings.kt` `owed`/`paid`.
- Failure scenario: restore on a new phone, WhatsApp scope owed. The owner adds WhatsApp: `addWhatsApp` makes the engine, `restoreOwed` starts on `calls` while the link flow and first sync start on other threads. Either the restore is serialised behind `BackupExclusive` and then replaces what the first sync already stored, or (if it fails, e.g. folder permission revoked) the scope stays owed forever and the same `confirm=true` restore runs at every app start for months, rolling a live account back to an old snapshot. Nothing tells the owner. Also the callback emits a state event only when `messages > 0`, so a restore that brought only chats looks like "nothing happened".
- Verified: code paths. Whether Go merges or replaces under `confirm` is SUSPECTED (read `backup.RestoreWithKey`).
- Fix: restore owed scopes only while the engine's store is empty (Go call returns "not empty" instead of replacing) and drop the debt after one failed attempt with a visible notice ("Restore WhatsApp backup: retry"). Pass `confirm=false` and let the owner confirm if rows exist. Test first: owed scope + engine with one message, assert nothing is replaced.

### I2. Reads still share one thread with a 30 s network wait (old 3, partly fixed)
- Where: `EngineService.kt:88` `reads = newSingleThreadExecutor()`, used by `Screen.load` (`:234`), `Notifier`, and search (`ChatListSearch.kt`). The 1 s wait for sender names was added, but the TDLib `getUser` thread still holds the lookup for 30 s (`final-android-fixes-open-questions.md` item 3).
- Failure scenario: Telegram reconnecting, an unknown sender arrives; the lookup thread is busy for 30 s; a second unknown sender queues behind it; names stay empty and search/refresh still wait on the same executor when more than one lookup is outstanding.
- Fix: give search its own executor (needs no ordering), cap name lookups to one in flight and negative-cache a failed lookup for a minute. Test: two hanging `getUser` calls, `Engine.read` still returns within 2 s.

### I3. `activeNotifications` binder calls on the main thread, 7 sites (old 15, skipped)
- Where: `Notifier.kt:175,257,279,301,457,578`, plus `Organising.kt`. Called from `main.post` handlers (`EngineService.kt:79`) and `onResume`.
- Failure scenario: a system_server under load (boot, many channels) blocks the main thread for hundreds of ms per call; a burst of 20 messages calls it 20 times, a visible hitch and in the worst case an ANR in the foreground.
- Fix: one cached snapshot of posted ids updated by the Notifier's own post/cancel (it already keeps `waiting`), refreshed off-thread at most once per burst. The "own change" the previous agent asked for.

### I4. Motion list: all six items still open (HANDOFF "FINAL FIX LIST, MOTION")
VERIFIED by grep at the cited lines:
1. `ThreadViews.kt:207,214` still two `DecelerateInterpolator()`; no shared `PathInterpolator(0.23f,1f,0.32f,1f)`.
2. `ThreadViews.kt:192,206` 8 dp rise applies to the owner's own sent message too (`:287` passes no "mine" flag). Fix: `arrive(view, reduced, rise = !message.mine)`.
3. `ThreadViews.kt:204,212` and `FolderTabs.kt:61` reduced motion returns with no cue. Fix: 100 ms alpha 0.6->1 for new rows; keep `setSelection` for tabs.
4. `ThreadViews.kt:196-199,287-290` `rest()` cancels a running arrival when a refresh rebinds the same row: `else` branch should skip `rest` when `view.animate()` of this message is running. Test with an arrival then a rebind within 100 ms.
5. `FolderTabs.kt:61` smooth scroll runs on every bind, also while a finger is down.
6. Ripple: only buttons (`Ui.kt:62,72,92`) and chat rows (`ChatListViews.kt:205`) have one; chips (`ChatListActivity.kt` chip builder), folder tabs (`FolderTabs.kt:388`), reaction cells (`ThreadMessageMenu.kt:82`) do not. Also carries UI-A finding A2 (1.3:1 default focus highlight).
No test exists for any of the six (`ThreadMotionTest` only checks the end state; see t4).

### I5. The three UI review sets: key items still open
Checked in code (not on a device):
- Scheduled delete has no confirm or undo: `ScheduledActivity.kt:87-93` goes straight to `cancelScheduled` (A I-5, B). Destructive with no undo is an escalation trigger.
- Raw engine text still shown: `Notifier.kt:184` ("stopped: ${state.stopped}"), `ChatListActivity.kt:219` ("Telegram stopped: $stopped"), `TelegramLoginActivity`, `BackupActivity` notes, `ScheduledActivity.kt:55-57`. The `Halts.kt` map covers only the banner.
- Times ignore the 12/24 h setting: `Organising.kt:64` (`"EEE HH:mm"`), `ScheduledActivity.kt:50` (`"EEE d MMM HH:mm"`), plus `BackupActivity` time. `Times.kt` exists for exactly this; use `Times.weekdayClock(..., Times.hour24(context))`.
- Cutout inset ignored: the `WindowInsets.Type.systemBars() | ime()` block is copied in `Screen.kt:46-49`, `BackupActivity.kt:169-172`, `FolderEditor.kt`, `SettingsActivity.kt`; none adds `displayCutout()`. Landscape on a notch phone clips content. One `Look.applyInsets(view)` fixes all (also a design win, see m1).
- Every action is a filled accent button (no primary), `chat_list.xml`; photos reserve no space until decode; avatar slot GONE shifts rows (C FL-1/FL-2); long press has no sighted cue (named accessibility actions only). All unchanged since the reviews.
- `strings.xml` has 0 strings (`res/values/strings.xml`): every literal is in Kotlin. Not translatable, and the "text grows 30%" layout check cannot be done with pseudo-locales.

### I6. Test flakes: causes found for four of the five named
See "Test quality" below: NotificationTest, ScheduledTest, CleanSlateTest, FieldLabelsTest and MediaTest each have a concrete mechanism. Ranked important because the suite is the only safety net for the 14 refactor commits and three consecutive full runs each had 1-3 failures.

---

## MINOR

- m1. Window-inset listener duplicated four times (see I5 cutout). `Screen.kt:46`, `BackupActivity.kt:169`, `FolderEditor.kt`, `SettingsActivity.kt`. Move into `ThemedActivity` (`Look.kt`); deletes ~20 lines and fixes the cutout once.
- m2. `Screen.load(inbox, halted)` is narrower now (`Screen.kt:25`), but `EngineNetwork` (scheduling + backup + registry) and the `Engine` object (`EngineService.kt`, 297 lines: session, pools, fan-out, foreground, registration) are unsplit; `TelegramSource.kt` is 1149 lines and `FakeEngineApi.kt` 1079. Deletion test: splitting `Engine` into `EngineSession` (open/close, `api()`), `EngineThreads` (reads/calls) and `Listeners` returns locality for three different bug classes. No behaviour risk; do after the flake work.
- m3. `MediaRows(activity: Activity)` with process-wide `Fetches.jobs` still pins the destroyed activity (`MediaView.kt:62,113`, `Job.by: Any`) until a download ends (old 18). Use an application context plus a callback holder cleared in `close()`.
- m4. Backup `runNow` waits 30 min and then stops waiting while the Go call goes on (`BackupJob.kt:112`, old 21). Also `note` is a captured `var` written by the callback thread and read after a timed `await`; make it an `AtomicReference`. Go-side cancel needed for the real fix.
- m5. A picture background is still decoded on the UI thread on resume (`ThreadBackgroundController.kt`, `BackgroundPicture.load`; old M3). Cache a `Bitmap` keyed by `lastModified`, decode on a worker.
- m6. `Ui.palette`/`LookChoices.resolved` per list row in link and suggestion adapters (`Linking.kt`, `NewChatActivity.kt`, `ScheduledActivity.kt`); `Look.of(context)` per activity fixed the activity case only. Build once per adapter.
- m7. Switch/RadioButton painted as filled buttons (`SettingsKit.kt:72,88`, A1/PASS-1 note): selected state may be invisible. Needs a device look; if selected state is carried only by fill colour it is a 1.4.1 failure.
- m8. Chat-list header still stacks up to eight accent buttons (`chat_list.xml:37-132`), contentDescription set on EditTexts (`SettingsKit.kt:54`: TalkBack never reads typed text), four fields without a name (`ScheduledActivity.kt:99`, `ThreadPersonMenu.kt:168`, `StepForm.kt:55`, chat search), no line height anywhere (`res/values/type.xml`), window title "Unified messenger" on every screen. From UI-A, unchanged.
- m9. `lockScreenText` travels in the look backup (`AppSettings` SCHEMA): restoring on a new phone turns text on the lock screen without a prompt. Exclude it from `export()` (privacy defaults should not be restorable) or ask once after restore.
- m10. `Backup.accountScopes` lists scopes as `WhatsAppAccounts.slots + InstagramAccount.NETWORK` (`BackupJob.kt:51`); a Telegram account has its own TDLib store but no scope, so it is never backed up or owed. Confirm that is intended (Telegram history lives on the server) and say so in the Backup screen text.
- m11. `onStopJob` returns false with work still running and the engine call continues after the job ends (`BackupJob.kt` job service, old 20). Documented as deliberate; add a `running` flag so a second job is refused instead of queued behind `synchronized(lock)` for up to 30 min.

## NIT

- n1. `ThreadRows.clock` still defaults `hour24 = true` (`ThreadRows.kt:66`, `ChatRows.kt:32,69`): a caller that forgets the argument silently shows 24 h. Make it required.
- n2. Five copies of the dark-mode test and three of the mark-letter expression noted in the earlier review; re-grep after Pass 1: `Look.of` should now own it.
- n3. `Ui.choice` double `keep`, shadowed `floor` (old N1) not rechecked; deslop pass worth a grep.
- n4. `AppIcons.sync` runs only when `state == null` now (`ChatListActivity.kt:185`), but is not gated on the icon having changed since the last sync (old N6).
- n5. `EngineService` notification has no content intent (old 38); `pendingWhatsApp` still public (old 39).
- n6. Dialog "first frame flash", bubble outline on a picture, translucency line in `2026-12-18-ui-design.md` (skipped, need a device or an owner edit).

---

## Test quality

### t1. `NotificationTest` (5 sleeps: `:39,153,306,331,478`)
- `nothingForTheThreadOnScreen_thenOneAfterLeaving` (`:184-193`): `fake.deliver("c1","m3",...)` right after `use{}` closes the scenario. `use` closes asynchronously; `onScreenPerson` is cleared in `onPause`/`onStop` on the main thread while `deliver` posts on the engine thread. If the delivery wins, the notifier still thinks the thread is on screen and posts nothing; `expect(BOB, DAN)` times out. The expectation of "nothing for the thread on screen" at `:189` proves only an absence at one instant. Fix: after `use`, wait until `Notifier`'s on-screen slot is cleared (an `eventually { assertNull(Notifier.onScreen) }` or a `settle` barrier on the main queue) before delivering; for absence, assert after a barrier, not a sleep.
- `:153` 30 ms sleep inside a poll loop, `:39/306/331/478` fixed 1-2 s "nothing happens" waits: on a slow emulator these pass for the wrong reason, on a fast one they cost 5 s per run. Replace with `settle(...)` on the notifier's handler plus `assertEquals` on the manager.
- Notifications are still read from the real shade (`posted()`), shared across tests; a leftover from the previous test (seen in batch 3) is the same mechanism. `@Before` should `cancelAll()` and wait until `activeNotifications` is empty.

### t2. `ScheduledTest` (`:52,98,126` sleeps; `aMessageThatMayHaveGoneIsToldWithDeleteOnly`, `:310-317`)
- The test calls `runDue()` then `posted(6).single()` with no wait. `runDue` is asynchronous (receiver `goAsync` + engine threads), so `single()` throws "no elements" when the post is late, exactly the 3/3-alone-green pattern. Fix: `eventually { assertEquals(1, posted(6).size) }` first, then the action assertions. The next test already uses `eventually` for its follow-ups, so the pattern is known.
- `:98/126` 300 ms sleeps for "not sent": use a barrier (`engineIdle()`) not time.

### t3. `CleanSlateTest` / `CleanSlate.kt`
- `CleanSlate.testStarted` runs a full `TestHooks.resetAll()`, three `SharedPreferences` reads, a Package Manager component query (`AppIcons.enabled`) and five `Settings.*.getFloat` reads per test, about 5 ms x 900 tests, harmless, but `AppSettings.clear()` uses `apply()` (async) and the next line may run before disk write; since `prefs.all` is in-memory it is consistent in-process, fine.
- The reported flake (a font scale write not visible to a process with no screen) was addressed by waiting on the setting only (`3c3195c`); the earlier two fixes were guesses ("suspected cache lag"), and the last commit was checked alone, never in a fourth full run. Treat as unproven: run the whole suite once more before the final sign-off.
- `dirtySystem()` reads `Settings.System.getFloat` for `high_text_contrast_enabled` under "secure": fine, but `Settings.*.getFloat` returns the default when the key is absent, so a setting that a test deleted (rather than set) is invisible; acceptable.
- The listener is registered in `build.gradle.kts` via `testInstrumentationRunnerArguments["listener"]`: running a class from Android Studio with a different runner argument skips it silently (documented in the open-questions file; add a first test in each class asserting `CleanSlate` ran, or fail loudly).

### t4. `FieldLabelsTest.theFolderNameAndTheBackupPassphraseHaveLabelsToo` (`:65-81`)
- Two activities are launched in sequence inside one test; the second `onActivity` reads `labelOf` immediately. `BackupActivity` builds `backup_pass`/`backup_pass2` and their labels in code (`BackupActivity.kt:131-135,166`) and, depending on `BackupWork` state left by an earlier test, may show a different branch (confirm dialog, running note) so the fields can be absent at that instant. The first scenario's `use` close is also not awaited. Fix: split into two tests (one activity per test), `eventually` around the label reads, and `BackupWork.reset()` in `@Before`.
- Same file: `theFieldsOfTheLayoutsHaveLabels` inflates only `telegram_login` (a map with one entry): the loop shape suggests more layouts were meant; either add `login`, `whatsapp_login`, `scheduled` or flatten it.

### t5. `MediaTest.aVoiceMessageStopsWhenItScrollsAway` (`:473-489`)
- Never reproduced in isolation. Mechanism candidates, in order: (a) `setSelection(60)` on a `ListView` of 60 text rows plus one voice row, with row heights that depend on font scale and density: on a short viewport the voice row may still be partly visible at selection 60, so `media.playing` stays "v1" and the assertion `null` times out; (b) the second `setSelection(0)` expects "Play" but the recycled row binds only after the next layout; (c) `AudioTrack` start on a WAV of 8 s silence needs an audio focus the emulator may deny after another test left a recorder open (the earlier long_press_timeout 1500 setting suggests the emulator was left dirty).
- Fix: compute the offset from `list.height` (scroll by `smoothScrollBy`/`setSelectionFromTop(60, 0)` and assert `firstVisiblePosition > voicePosition`), wait on `media.playing` only, and add `scenario.onActivity { it.media.stopAll() }` plus audio focus release in `@After`.
- `filesOnScreenCountAsUsedOnceAndWithoutARequest` (`:652-656`) polls then sleeps 300 ms to prove "no second touch". Use a barrier on the media executor, then assert `touched`.

### t6. Sleeps overall
68 `sleep(` sites remain (`grep` of `androidTest`), not 62: `WhatsAppLoginTest` 7, `TelegramAuthTest` 7, `TelegramNotificationTest` 6, `WhatsAppInboxTest` 5, `TelegramLoginScreenTest` 5, `NotificationTest` 5, `InstagramInboxTest` 4. Pass 3 states "no mutation checks for sleep->barrier changes": each converted site should be shown red by deleting the production line that the wait guards. Without that, `settle(td, source)` may return immediately and pass for the wrong reason.

### t7. Smaller points
- `ThreadMotionTest` weak assertion from the earlier review: confirm it now reads alpha before the first frame (old I5), else delete it.
- `useFake` still does not reset hooks; only `CleanSlate` does. A class run without the listener leaks (see t3).
- `TestHooks.resetAll()` returns a list of names it found dirty for logging only; make it fail the test in CI (`-e strictCleanSlate true`) so leaks are fixed, not logged.

---

## Review of the quality passes

- Look/factory (Pass 1): good seam (`Look.of(context)`, `lookKind` attribute, factory paints at inflation); tags, `restyle`, `look_kind` deleted. Honest caveat in HANDOFF: not a true theme overlay, colours still repainted by `look.refresh()`. `Look.kt` is 205 lines and mixes insets, dialogs, secure flag and theming: split `ThemedActivity` from `Look`. Four code-built dialogs still use `paintDialogContent` (old M6 partly open).
- Split activities (Pass 2): `ThreadActivity` 430, `ChatListActivity` 415, `SettingsActivity` 72 lines: shallow-to-deep move is real. Remaining shallow modules: `ThreadComposer`, `ThreadPaging` expose many methods to `ThreadActivity`; check they hold their own state rather than reading the activity's fields.
- `Times.kt`: one clock helper is good; the defaults (`hour24 = true`, n1) and three places that do not use it (I5) undo part of the point.
- Typed `AppSettings`: `Setting<T>` with `accepts` is a real fix of old I1 (`AppSettings.kt:25-45,112-130`); `NET + network` keys are handled outside the schema (`known()` special case); give the network colours a `Setting` family instead.
- Typed error codes (`um:send-rate`, `um:picture-rate`): parsed in one place (not re-read); keep the Go `ErrPictureFailed` wrapping noted in the Go report.
- Backup scope per account: see I1 (restore of owed scope lacks safeguards) and m10.

## Skipped items from `final-android-fixes-open-questions.md`: status now
| Item | Status |
|---|---|
| I5 sleeps | Partial (68 left), t6 |
| I7 first-run long-press hint, Send tooltip | Open (needs decision) |
| I9 strings.xml, fixed 24 h thread clock | Open (0 strings; clock default n1) |
| M3 bubble outline, N3 dialog flash, N6 translucency | Open, need a device / a plan edit |
| M8 PIN and `Ui.form` labels | Open (m8) |
| Old 15 `activeNotifications` on main | Open (I3) |
| Old 20/21 job stop, timeout | Open (m4, m11), needs Go cancel |
| Old 24 closed client | Partly, no test of `Wire.send` |
| `Screen.load` whole engine | Fixed (now gets `inbox`) |
| `EngineNetwork` split, `Engine` split | Open (m2) |
| Restore gap | Implemented, unsafe (I1) |

## Not verified
Nothing run: no suite, no device, no TalkBack, no RTL or 200% look. All flake mechanisms above come from reading the tests and sources; none was reproduced.
