# Not built, Part A: what was done, what was left, and why

Branch `not-built` (from origin/main). Not pushed.

## Done

- **Read receipt "owed" mark kept across a restart** (task 5). Migration 18 adds `um_receipt_owed (chat_id)`. It is listed in
  `leftOutTables` of `store/export_test.go`, so it is not in the backup (the owner's rule: a mark of this phone). `MarkRead` writes it
  through to the store; the in-memory map stays as a fallback for when the write fails. Tests: `store/receipt_test.go`,
  `TestMarkReadOwedAcrossARestartIsTold` (red before the change, on the old code the receipt was lost). `testdata/v17` is the
  schema of version 17, for the upgrade test.
- **Strings to `strings.xml`** (task 1), in five commits: settings, backup, folders and chat-list buttons, thread/share/media/login/
  scheduled/new-chat, notifications and receivers. Same text; tests unchanged. Values with `%1$s` replace the concatenations.
- **One filled action** (task 3): `Ui.form` paints the first button filled and the rest tonal (login choice: "From a computer" filled,
  "In this app" tonal; the computer-code screen has only Cancel, which is tonal, no filled button there); backup setup: Start backing up
  filled, Choose folder and Restore tonal; settings: "Use this colour" is the one filled button, the rest (presets, Set/Reset, picture
  buttons) tonal; the history choice: first option filled, "Skip history" on the PIN step tonal.
- **Radios and switches** (task 4): new `Look.Kind.CONTROL` (`lookKind` value 4): no fill, text colour on the screen's ground, the mark
  tinted (accent where it reads, else text colour; muted when off). The state is the dot or the thumb's side too.
- **Fields built in code** (task 4): the scheduled edit dialog ("Message"), the typed person name ("Name") and the PIN ("PIN") have a
  label that stays (`Ui.fieldLabel`, `labelFor`).
- **Splits** (task 2): the dialog and configuration parts of `Look` went to `LookDialogs.kt` (extensions, same call syntax);
  the accounts added at run time and the WhatsApp code wait went to `EngineAccounts.kt` (extensions on `Engine`, `synchronized(Engine)` where
  `@Synchronized` was). Moves only.

## Tests changed, and why

- `BackupScreenLookTest.theSetupScreenMeetsTheFloorsAndItsButtonsAreOnTheAccent` asserted the accent fill on Choose folder and Restore. Task 3
  asks for one filled action, so those two are tonal now (fill = accent container); the assertion for Start backing up is unchanged.
  `OneActionTest` pins the new rule.

## Left, and why

- **Strings left in code** (no Context there, or the text is the identity of something): enum labels (`ThemeChoice`, `Density`, `AppIcon`,
  `ChatFilter`); `ChatRows`, `ChatListController`, `ThreadRows`, `ThreadViews`, `Organising`'s time choices and `ScheduleState` texts (pure
  objects the tests call without a Context); `ChatListActions` and `ScheduledActivity`'s item menus (the text is what the code matches on);
  `Halts`, `Source`, `Outgoing`, `Recorder`, `Telegram*` messages (exceptions and engine answers); `Share` and `NewChat` model classes
  (no Context; a first attempt did not compile and was undone); `Notifier`'s channel specs and `LockScreen`'s default title (static);
  strings with a leading or trailing space and sentences glued from fragments (`" You will leave the group."`).
  There is only one locale, so nothing is lost by it; moving them needs those objects to take a Context or a string provider.
- **`EngineNetwork` split**: the interface is already the sum of six parts (`EngineApi.kt`); cutting `Source.engine` to narrower types changes
  every fake and every caller of `backupRun` and `schedule`. Not done.
- **Chat-list header, at most three accent buttons**: in the default state the toolbar shows New chat, Same person? and More (three);
  the fourth, New Telegram chat, shows when Telegram is logged in. Moving it into the More panel changes
  `TelegramNewChatTest.newChatButtonsForEachNetwork` (it expects the button visible without opening More) and costs a tap. Left as is;
  `OneActionTest.theHeaderOfTheChatListHasAtMostThreeButtonsOnTheAccentAtOnce` pins the default state. Owner's call.
- **Chat search field**: it has a hint ("Search people, groups and messages"), which a screen reader reads, but no label that stays;
  a visible label would cost a line of the header. Left.
- **Radio/switch look**: checked by tests (kind, no fill, contrast of the text and of the mark), not by eye on a device.

## Tests

- `InboxTest.aRowSendsToItsOwnNetwork` failed twice in a row in a partial run with a "Send at" time picker open over the thread, and also on
  origin/main (checked in a clean worktree of 50aa1d7): the click on Send was taken as a long press. It passed in both full runs. Not caused by this
  branch; not touched.
- `ThreadActionsTest.anEditSurvivesARotationAndStaysAnEdit` failed once in a long run, passed alone.
- `LoginScreenTest.aLoginFromTheComputerReachesTheEngine` failed once when the host slept in the middle of the run (the test took 38797 s).
- Full instrumented suite, twice (959 tests each): run 1 failed `CleanSlateTest` (known flake, "font_scale is 1.3, not 1.0 yet") and
  `LoginLooksTest.theStepFormIsOnTheTokensAndItsButtonsOnTheAccent` (a real consequence of task 3: Skip history is tonal now; the test was
  changed, see above); run 2 failed only `CleanSlateTest`, which then passed 3 of 3 alone. Go: `go vet ./...` and `go test -p 1 ./...` green.
