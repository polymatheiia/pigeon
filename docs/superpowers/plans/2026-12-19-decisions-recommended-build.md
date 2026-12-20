# Owner decisions, answered "as recommended" (2026-12-19) and what to build

Branch `decisions` from `origin/main` (932b6c5). One fix per commit, test first, no push. Sources: `quality-{go,android}-fixes-open-questions.md`, `final-{go,android}-fixes-open-questions.md`, `2026-12-18-owner-decisions-recommended.md`.

## Answers
1. WhatsApp/Instagram backup scopes restored on a new phone: restore when the account is added later. Prefer the app side (Android keeps the owed scope and runs the restore once that engine has started), no engine redesign. Non-destructive; an account's store lock must be held (Go takes it) so the restore cannot race the first sync.
2. `ErrSendRate` stays 30 sends a minute.
3. Drop `um_scheduled.reply_to`: migration 16, remove from backup extras, old backups must still import (pin with an old-format fixture).
4. FTS5 search: measure the current search on a 200k-message store first. Migrate (migration, virtual table, triggers) only if a typical search takes over 200 ms; otherwise record the numbers and leave.
5. Unlink memory: persist in a table (same migration 16 if possible). Not in the backup.
6. Pictures of people the network already named: option 1, store the mxc URI in a new `um_mx_profile` column, fetch from it, NOT in the backup.
7. M5 restore marks backed-up files evictable: no, keep the log warning only.
8. `activeNotifications` on the main thread: a cache refreshed once per notification burst on a worker thread; accept short staleness.
9. UI: one filled primary action per screen, the rest tonal or outlined; reserve photo space from known dimensions; keep the avatar slot INVISIBLE not GONE; first-run long-press hint; extract literals to `strings.xml` (mechanical, own commits).
10. Refactor splits `Engine`/`EngineNetwork`/`Look`: yes, each as its own behaviour-free commit, last.
11. Calls (R17): build nothing; owner answers stand as recommended in the older file.
12. Scheduled restore: already held as `late`; nothing to do.
13. Also do: Go cancel for backup `runNow` is done (`BackupCancel`); check Android uses it for the 30 min wait (m4).

## Order
Go first (3, 5, 6, 4-measure, 1 Go part), then Android (1, 8, 9, 10), full suite twice. Report to `docs/superpowers/plans/decisions-open-questions.md`.
