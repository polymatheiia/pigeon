# Thermo-nuclear code quality review of branch `final` (2026-12-19)

Sampled review (not the Go side, not all new files). Verdict: structure debt from the UI build. Behaviour is covered by tests; every change below must keep behaviour and keep the suite green. Keep all view ids and strings used by tests (update tests deliberately if a string must change).

## Blockers
1.1 `ThreadActivity.kt` grew 1113 -> 1241 lines (79 functions). Decompose: `ThreadBackgroundController` (picture ask/cancel/cache, lines ~271-309), a `Composer` (field, drafts, reply bar, chip), scroll/paging code. Target < 800 lines.
1.2 Theming by tree-walking restyle plus string view tags (`Ui.kt:40-50,132-141`, `android:tag="text"/"keep"`, `R.id.look_kind`) is magic and already caused a bug (`3af0761`). Code judo: make the chosen accent a real theme attribute: a palette from the generator becomes a ThemeOverlay applied at `attachBaseContext` (as `Look.wrap` already does for text size); `App.Button`/text variants read `?attr/...`; delete `restyle`, `Kind`, tags, `filled/text/choice/keep` where the theme does it. Only code-drawn views (bubbles, tabs, row marks) read a palette.
1.3 Dialog theming hack (`Ui.kt:190-251`: hierarchy listener + one-shot global layout listener repaint). Use the theme overlay for dialogs (ContextThemeWrapper); delete `paintDialogViews` and both listeners; keep `showThemed` only for dismiss-on-destroy tracking.

## Missed simplifications
2.1 `Ui.palette(context)` rebuilds `LookChoices.resolved(AppSettings, dark)` and is called from 10 files; dark-mode detection repeated. One `Look` object per activity.
2.2 `ChatRows.kt` and `ThreadRows.kt` duplicate badge/mark/time formatting; `ThreadRows.clock` fixed 24h vs ChatRows year rule. Format time once.
2.3 Deferred splits: `Screen.load` gives every screen the whole engine; `Engine` object split; `EngineNetwork` split; `TelegramSource.kt` (1272) and `FakeEngineApi.kt` (1192) over 1k and undecomposed; fake/real drift (contract tests only for folders and backup).

## Spaghetti growth
3.1 `ChatListActivity.kt` (599): chips, tabs, More panel, empty states, header cap, long-press, folder dialog, search all inline: extract a `ChatListState`/controller like `ThreadState`; layout and code both encode the same collapse rules.
3.2 `SettingsActivity.kt` (515, in-code view building, inline accent/network/background logic ~404-465): split per section (`AccentSection`, `NetworkColoursSection`, `BackgroundSection`), each testable alone.
3.3 Backup restore gap: `Backup.engines` only covers existing engines (BackupJob.kt:50), so WhatsApp/Instagram scopes are never restored when the account is added after a restore on a new phone. Fix the model: a source's backup scope belongs to the account; restore when the account's engine is created (or create the engine first), not a special case in `BackupJob`.

## Boundaries and types
4.1 `AppSettings` should be one typed schema (key, type, default, validator) driving getters, export and import (replaces the per-key import patch `ceb6219`).
4.2 Go->Kotlin errors matched by substring ("sending too fast", "asked too fast" in `Halts.error`, `Pictures`): add typed error codes across the gomobile boundary (gomobile drops return values on error: use a stable code prefix or sentinel parsed in ONE place).
4.3 Magic XML tags (see 1.2).

## Tests
5.1 ~98 `sleep` sites: give threads an observable idle point (like `engineIdle()`) and replace sleeps where it is honest.
5.2 `CleanSlate` resets global state tests should not own: reduce what tests leak.
5.3 Circular assertions (`ThreadLayoutTest` etc.) compare the screen to the same palette functions it calls: use literal expected colours.

## Order
1) 1.2, 1.3, 2.1. 2) 1.1, 3.1, 3.2, 2.2. 3) 4.1, 4.2, 3.3 (Go + Kotlin), 2.3, 5.x.
