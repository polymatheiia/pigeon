# Store export/import: open questions

1. Restore now stops at the first failing piece and returns the counts of the pieces already committed with the error (before, any failure rolled everything back and returned empty counts). The app side ignores the counts on error today. Should the error JSON carry them, so the owner sees "restored 3 of 5 months, run again"?
   DECIDED (as recommended): the error carries the counts. `backup.StoppedError` says "restored N of M months (chats, messages, files); run it again to finish: cause"; the backup screen shows the counts.
2. Order is app piece first (chats, links, pins, snoozes, scheduled), then one transaction per chat-month. A message in a month whose chat is not in the app piece (damaged app piece, index scan) is still stored without a chat row, as before; `UpsertMessage` would create a blank chat. Should `Import` create it? Left as before, to change nothing the owner did not decide.
   DECIDED (as recommended): `Import` does not create blank chats; left as is.
3. A message unsent here but live in the backup used to get a media row inserted on restore (the old code did not check). `Import` now gives an unsent message no file and no reactions, as `UpsertMessage` does. Behaviour fix, covered by `TestImportMessagesKeepsAnUnsentMessageEmpty`. Confirm it is wanted.
   DECIDED (as recommended): the unsent-media fix stays.
4. `um_scheduled.reply_to` and its piece field stay (owner decision pending, per the handoff). `Import` writes it through unchanged.
   DECIDED (as recommended): left as is.
5. `DB()` is still used by `localmatrix/connector.go`, `core` tests and the store's own tests; only `backup` is guarded. `storetest` (new package under store) is the way tests outside the store touch tables; it is test-only and not imported by shipping code.
   DECIDED (as recommended): left as is.
6. `Install` in `backup` is kept as a one-line call to `EnableTombstones` so `mobile/backup.go` and its callers did not change. Should `mobile` call the store directly and `Install` go?
   DECIDED (as recommended): done. `backup.Install` is gone; `mobile` calls `EnableTombstones` directly.
7. Preview after a restore that stops: a rerun refreshes the preview only for chats where it inserts messages. Pieces are applied whole, so a committed piece always refreshed it; no gap found, but it relies on that.
   DECIDED (as recommended): left as is.
