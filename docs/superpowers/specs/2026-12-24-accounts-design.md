# Up to five accounts per network, and an Accounts screen

Owner's decisions (2026-12-24): up to 5 accounts per network, with a disclaimer that more accounts mean a higher chance of
a ban; login and logout of networks become a separate part of Settings.

## Slots
A slot is an account's network name everywhere (events, chat keys, files, person links, backup scopes).

| kind | slots | first one |
|---|---|---|
| Messenger | `messenger`, `messenger2` ... `messenger5` | the session's own engine, always there |
| WhatsApp | `whatsapp1` ... `whatsapp5` | added by the owner |
| Instagram | `instagram`, `instagram2` ... `instagram5` | added by the owner |
| Telegram | `telegram`, `telegram2` ... `telegram5` | there in builds with Telegram |

Existing names do not change, so nothing is migrated. Each slot beside `messenger` has its directory `filesDir/<slot>`, its
database key `filesDir/<slot>.key` and a marker file `added`. `Accounts` (Kotlin) is the one place that knows slots and
kinds; code that means "a Messenger account" asks `Accounts.kindOf(network)`, and code that means the session's own engine
compares with `Accounts.HOME`. The session's engine keeps the registry of persons and folders for all slots.

## Engine
`OpenMessenger(dataDir, key, fileKey, source, listener)` for messenger2 to 5; `OpenInstagram` takes `source`;
`OpenWhatsApp` takes whatsapp1 to 5. An unknown source is refused. Limits, stops and files are per engine. Two engines of one
kind in one process must not share state (cookies, device identity, loggers, caches): shown by tests.

## App
- Settings has one button "Accounts", which opens `AccountsActivity`: a heading per kind, under it each account (label,
  state, its one step, Log out), then "Add another X account" while a slot is free. The line over the chats leads there.
- Adding a second or later account of a kind first shows a dialog: more accounts on one phone raise the chance that the
  network limits or bans them, all of them and not only the new one; Cancel / Add anyway. Not shown for the first account.
- Labels: "Messenger" alone; as soon as a kind has two accounts each is told apart by its number and, once known, its name.
- An account that was added but never logged in can be removed.
- Web logins of two accounts of one kind do not see each other's cookies: the web login's storage is wiped before each login.
- Marks and colours follow the kind. Folder rules by network keep naming slots.
- A person's merged thread, search, backup and notifications treat every slot as they treat a network today.

## Not in this part
Moving a login between slots; more than five.
