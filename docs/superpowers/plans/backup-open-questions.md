# Backup: open questions and the option taken
- Scope: the Messenger, WhatsApp and Instagram engines each have their own store, so one folder holds one scope per engine (names hashed with the scope); the spec says nothing. Taken: scopes, one header and passphrase for all.
- Pins, snoozes and scheduled messages are not in this branch's store: the host passes them as strings by key into the app piece and gets them back on restore. Taken: generic extra map, wired from Android only for what exists here (settings).
- "Never because the app does not have it": deletes are known by SQL triggers on the store's tables, not by diffing. Taken: triggers (the store's code is untouched).
- Restore into a store that has chats: spec silent. Taken: needs a confirmation and only adds, live data wins; logins are never touched (the backup holds none).
- Disappearing and view-once content: the store does not mark it, so it cannot be left out yet. Taken: nothing is marked; revisit when the engines report it.
- Failed, pending and unknown sends are left out of the backup (unsent text must not linger). Taken: only settled messages.
- Media over 100 MB in cache are backed up like any file (streamed in 1 MiB chunks). Taken: no size cap.
- The KDF cost (argon2id 3 passes, 64 MiB, 4 lanes) is the builder's choice. Taken: those values.
- Restore of a scope whose engine does not exist yet (a WhatsApp account not added on a fresh install): Taken: restored when the account's engine is added, not before.
