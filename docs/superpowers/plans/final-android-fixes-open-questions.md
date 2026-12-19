# Final Android fixes: open questions and what was not done

Branch `android-fixes` (from `ui-build` 9a66dc7). Sources: `reviews/2026-12-19-final-android-review.md` and `reviews/2026-12-19-final-ui-review.md`.
No file under `engine/` was touched.

## Go API needs (nothing here was changed on the Go side)

1. Backup `runNow` timeout (old 20/21, M1): the Go call cannot be cancelled. The app now catches every throw and the job service always finishes, but after the 30 minute wait the engine call goes on in its thread. A `Cancel`/context on `BackupRun` would let `runNow` stop it.
2. Restore gap for WhatsApp and Instagram scopes (review C, SUSPECTED, not verified, no code written): `Backup.engines` covers only engines that exist on the phone. If the account's engine is added after a restore, nothing restores its scope. Needs either a Go call that restores a scope when an engine is added, or the app to add the engines before it restores.
3. Telegram name lookup (old 3): the app now waits at most 1 s for a sender's name and tells the thread when it arrives; the TDLib `getUser` itself cannot be cancelled and still holds its own lookup thread up to its 30 s.

## Owner decisions applied (recommended defaults), to confirm

- Lock screen is private by default: `VISIBILITY_PRIVATE`, a generic public version ("New message", "Reminder", "Connection stopped", "A scheduled message was not sent"), `setLocalOnly`, the reply action asks for the unlock (API 31+). Settings has "Show message text on the lock screen", default OFF, kept in `AppSettings` (key `lockScreenText`) and in the look backup with type-checked import.
- The channel `lockscreenVisibility` is not what decides this: on API 37 the system reads it back as -1000 (it ignores the app's value). Per-notification visibility and the public version are what work. The channel `messages_text` is the twin that is used when the owner turns the text on. Channels that exist from an older install keep their old settings; the notification-level values still apply.
- `supportsRtl=true`, `paddingStart/End`, application icon, `ChatListActivity` not exported (a launcher alias stays exported).
- Halted networks and failed calls: a sentence and the next step, with the engine's code or text in a smaller "Details" line (`Halts.kt`). Unknown codes get the generic text.
- Chat-list header: capped at 35% of the screen height inside a scroll; rarely used actions (Backup, Log, Folders, Settings) sit behind "More". The filter chip "All" is now "Everything" (the folder tab keeps "All"); tests were changed on purpose.
- Login step forms, Telegram login and the new-chat form scroll (ScrollView, fillViewport); the composer stacks its buttons under the box at font scale 1.3 or more.
- Folder rules editor (I6): built, because `EngineFolders.createFolder` and `setFolderRules` take `FolderRules`. Editing an existing folder calls `setFolderRules` only when the rules changed.
- `PaletteGenerator` solves `muted` against `accent_container` too; the extreme accents (yellow, green, cyan, lime, magenta, orange) are in the test. The default-accent colors.xml were not changed by it.
- Caption text is 13 sp (N5). A folder tab draws its muted unread count as "+N" in the muted colour (M4). The first "Move up" and the last "Move down" are not shown rather than dimmed (M6).

## Items done in part, or not done, with reasons

| Item | State | Reason |
|---|---|---|
| I5 sleeps (98 sites) | Partial | `engineIdle()` is a barrier over the engine's two queues and `settles()` in `NewChatTest` and `MediaTest` use it. The other 90-odd sleeps wait for things on threads of their own (share copy, recorder, TDLib fakes, the notification shade); a barrier would make them pass for the wrong reason. Each needs its own event to wait for. |
| I5 hooks | Done | `TestHooks.resetAll()` puts back the folder factory, clock, extras, restore extras, the time picker, the alarm hooks, `startLink`, `Share.stallMS/totalBytes`, the receiver give-up, and resets `BackupWork` and `Drafts`; run by `CleanSlate` before every test (it is not called in `useFake`, because tests set a hook and then call `useFake`). |
| I7 long-press cues | Partial | Chat rows, message rows and Send have a named accessibility action ("Pin, snooze, folders and more", "React, reply, copy and more", "Send at a chosen time"). NOT done: a visible first-run hint line, and a tooltip on Send (a tooltip needs a long press, which Send already uses for scheduling). Needs a decision on where a one-time hint may live. |
| I9 strings.xml | Partial | Plural resources (`people_count`) and the 12/24-hour connection time are done, as are the hard-coded "connected 3 times" and `Locale.US`. The rest of the app's literals were not moved (the owner said only where cheap). Message times in `ThreadRows.clock` still use a fixed 24-hour `SimpleDateFormat`; left on purpose: the thread tests assert the format. |
| I8 Reconnect | Done with C2 | Reconnect is as wide as its banner; it is not inside the banner view itself. |
| M3 bubble outline | Not done | Marked "unverified" by the review (it depends on how bubbles look on a picture background). Needs a screenshot, so left to the owner. |
| N3 dialog first-frame flash | Not done | Marked "unverified"; needs a device capture. The M6 fix paints dialog list rows as they are made. |
| N6 translucency | Not done in code | Nothing is translucent. The line to remove is in `docs/superpowers/plans/2026-12-18-ui-design.md`, which is untracked in the main worktree and not in this branch: remove "a little translucency on bars and sheets" there, or build it with the reduced-transparency fallback. |
| M8 labels | Partial | Telegram login, new chat, folder name and the backup passphrase fields have visible labels. The PIN field of the step form and the generic `Ui.form` fields keep their hint only (the text above them says what they are); the search field is the accepted case. |
| Old 15 `activeNotifications` on the main thread | Not done | Seven call sites in `Notifier`/`Organising`; moving them off the main thread changes the order in which posts and cancels happen. The call is a binder round trip that is fast in practice. Needs its own change with its own tests. |
| Old 20/21 job stop and timeout | Partial | The job always finishes and never kills the process. The engine call cannot be stopped without a Go API (see above). `onStopJob` returns false on purpose: the job is periodic. |
| Old 24 closed client | Partial | `TdClient` and `JsonTransport` already refuse a call after close; `Wire.send` now does too. The `Wire` class needs TDLib to be tested, so that line has no test of its own. |
| Part C `Screen.load(api: EngineApi, ...)` | Not done | Every screen still gets the whole engine; narrowing it touches every screen. See `engine-source-open-questions.md`. |
| Part C `EngineNetwork` bundles scheduling and backup | Not done | The no-op defaults are gone (compile-time check). Splitting the interface is a larger change. |
| Part C `Engine` object split | Not done | Left as is; the main-thread open is now refused (without being remembered as the engine's failure). |
| Old 33, 36, 37 | n/a | 33 was already fixed, 36 is the manifest icon (done), 37 (`USE_EXACT_ALARM`) stays for sideloading. |

## Fixes whose test was written with the fix, not seen failing first

- Lock-screen Settings switch (`SettingsScreenTest`), receivers' hang test (`ScheduledTest`), `Snapshot.tell` outside the lock (`InboxSnapshotTest`), and the connection-time text (`ChatListTest`).
- `TdHub` (receive loop): the first test did not compile before the class existed, so its first run was a compile failure, not an assertion failure. The same goes for `KeystoreWrap`, `LogTail`, `Source.engine`, `TestHooks` and `ThreadRows.senderColour(networkColours)`.

## Notes for the integration run

- Targeted classes were run one group at a time while the Go agent was busy. The full suite was not run here.
- `FolderEditorTest.everyButtonIsAFingerHigh...` now expects 7 buttons or more instead of 9, since the end buttons are not shown.
- `useFake` does not reset the hooks; `CleanSlate` does it per test, so a run without the listener (for example from the IDE) leaves hook leaks to the test's own `@After`.
