# Store export/import: backup stops writing raw SQL into store tables

Status: design agreed with the owner (grilling, 2026-12-18); NOT built. Build only after review-fix batches 1 and 2 (`2026-12-18-review-fixes.md`) are merged on `one-thread`, because both edit `backup/restore.go`. Separate PR.

## Problem
`backup` reads and writes `um_*` tables through `st.DB()` (about 25 raw statements, plus about 25 in its tests). The store's real interface therefore includes its schema. Restore has its own copy of the write rules and has already drifted from `UpsertMessage`: no `folded_name` on media, no `AND NOT unsent` in the preview query, hand-rolled person and link inserts. Tombstone triggers are installed by `backup.Install` on store tables, outside the store's migrations.

## Decisions
1. Seam: `store` owns plain Go row types (chats, messages, media, reactions, links, person profiles, pins, snoozes, scheduled) and two entry points, `Export` and `Import`. `backup` keeps its wire structs (`pmsg`, `pmedia`, `plink`, `appPiece`...), digests, chat-month grouping and merge-only logic, and maps to and from the store types.
2. Wire format unchanged: `formatVersion = 1`, `UMP1` magic, same piece JSON, same digests. Existing backups restore; an unchanged piece is still skipped.
3. `Export`: messages per chat in time order through a callback or iterator (no whole-chat slice); the small tables as one struct. `store` applies the "what is backed up" filters (no requests; no pending, failed or unknown messages), so `backup` knows nothing about `status` or `request`.
4. `Import`: a separate insert-if-absent path in `store`, never overwrite. It shares helpers with `UpsertMessage`: text folding, media `folded_name`, the preview rule (with `AND NOT unsent`), person sync. It is not a flag on `UpsertMessage`. Existing exceptions stay: `MarkUnsent` for a message unsent in the backup but live here, fill an empty media path, fill an empty person name or picture, reactions only on non-unsent messages, scheduled `sending` becomes `unknown`.
5. Person groups: `Import` recreates multi-chat person groups faithfully (today's `LinkChat` cannot). A group in which every chat already has a person is left alone except for filling an empty name or picture.
6. Atomicity: import per piece (one chat-month, plus the app piece) in short transactions. Restore is add-only and idempotent, so a partial restore is valid and a rerun finishes it. `Import` returns the file paths it orphaned; `backup` deletes them only after that piece commits. Media files are still restored before the transaction with the hash verified.
7. Tombstones: the three `AFTER DELETE` triggers, `um_backup_tomb` and `um_backup_state` move into the store (a migration `12-backup.sql` for the tables; the triggers stay opt-in through `store.EnableTombstones()`, called by `BackupSetup`, `BackupRun`, `BackupRestore` as `Install` is today, idempotent). `store` exposes `Tombstones`, `ClearTombstones(n)` and the backup-state read and upsert. Nothing is recorded until backup is set up.
8. Tests: the raw `st.DB()` assertions in `backup/*_test.go` move to store read methods or a test helper in `store`. `TestEveryTableIsCoveredOrLeftOutOnPurpose` moves into `store`. Behaviour tests (folder in, store out, second run writes nothing, second restore adds nothing, logins untouched, delivery after restore shows each message once, nothing restored is pending, two stores share one folder) stay in `backup` and `mobile` with unchanged signatures.
9. `DB()` stays as it is. A test in `backup` fails if the package uses it again. Narrowing it (for example `MigrationDB()` for `localmatrix/connector.go:126`) waits for the other architecture candidates.

## Left alone
Backup encryption, folder layout, index and scan fallback, scope handling, and the Android side (`BackupActivity.kt`, `Backup.extras`, which review item 29 deletes separately).

## Steps (each its own commit; tests first)
1. Add the store row types and `Export`, with tests through the store; switch `backup` reads (`run.go` ~565-600, `extras.go` reads) to it. Digests must not change: add a test that the same data gives the same digest before and after.
2. Move tombstone triggers, tables and state accessors into `store`; `Install` becomes a call to `EnableTombstones`.
3. Add `Import` with its shared helpers; switch `restore.go` and `extras.go` writes to it, one piece per transaction, deleting orphaned files after commit.
4. Move the raw test assertions and the table-coverage guard; add the "backup does not use DB()" test.
5. `go vet`, `go test -p 1 ./...` with `-race` on `backup`, `mobile`, `store`; rebuild the AAR; run the backup-related instrumented classes.

## Risks to check while building
- Restore from a backup written by the old code (keep a fixture).
- A crash between pieces: rerun must finish and add nothing twice.
- Triggers fire on restore's own deletes and bridge cleanup; confirm they only record while enabled.
- `Import` into a store that has live chats still needs the confirm flag (`ErrNeedsConfirm`), unchanged.
