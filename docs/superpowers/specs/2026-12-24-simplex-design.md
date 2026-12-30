# SimpleX in Pigeon: design (2026-12-24; spike on branch `w-simplex`)
"Seen" = checked here on the official arm64 APK.
## Decided
Core from their signed APK, pinned; size accepted, arm64 only, native libraries compressed; version 1 has both a new
profile and moving one in; history must be backed up; always connected while an account exists, Tor off with a switch.
Shape: core v7.1.10 ([release](https://github.com/simplex-chat/simplex-chat/releases/tag/v7.1.10)), our JNI shim and UI beside Telegram in Kotlin, one database per slot.
## Library: where from, checks
- Releases publish no separate core library; it is inside the APKs ([assets](https://github.com/simplex-chat/simplex-chat/releases/expanded_assets/v7.1.10)). `simplex-aarch64.apk` 89 MB,
  sha256 `8240ff68c2ee53fc87d198150000875d2b5167af8fa830ea3283de0fa1ccac62` (downloaded, matches). Signer cert (seen)
  `3c52c4fd3cad1c07c9b00a7080e358fab9fefcb8af5aec147765f16d0f21ad85` (CN=Evgeny Poberezkin, O=SimpleX Chat).
- Built: `scripts/fetch-simplex.sh` (+ tests): APK sha256, signer, sha256 of `libsimplex.so`, builds `libpigeonsx.so`, output in git-ignored
  `android/app/simplex/libs`. Gradle packs it when present (`BuildConfig.SIMPLEX`), the app builds without it.
- **No x86_64**: the flake has only aarch64 and armv7a Android targets ([flake.nix](https://github.com/simplex-chat/simplex-chat/blob/v7.1.10/flake.nix)). Emulator tests use a fake transport.
- From source: `nix build ...aarch64-android:lib:simplex-chat` and `:lib:support` ([build-android.sh](https://github.com/simplex-chat/simplex-chat/blob/v7.1.10/scripts/android/build-android.sh)). Official figures for
  all arches: about 150 GB, 20 h, 16 GB RAM ([reproduce](https://simplex.chat/reproduce/)).
- Reproducibility: upstream says APKs are bit-for-bit reproducible, built on two machines; verifier key
  `BBDF 7BDA D154 8B16 836A F5B9 D53B DFD1 53C3 66BA`. So a later own build can be compared with our extracted files.
- Size (built): only `libsimplex.so` is needed (218 MB unpacked, 45 MB in our APK): `libsupport.so` is not linked (the core has no
  symbol outside bionic; confirm on a phone). With SimpleX all native libraries are compressed: the two-ABI debug APK is 150 MB
  (release without it today: 188), installed about 455 MB on arm64 (APK plus unpacked libraries), about +270 MB over today.
- Licence: AGPL-3.0, same as ours. We ship their binary, so: licence text, a link in the app to the exact source tag (with the
  pinned forks in [cabal.project](https://github.com/simplex-chat/simplex-chat/blob/v7.1.10/cabal.project)), notices for OpenSSL (Apache-2.0), SQLCipher (BSD style), GMP (LGPL), GHC.
- Server rules ([PRIVACY.md](https://github.com/simplex-chat/simplex-chat/blob/v7.1.10/PRIVACY.md), "3rd party client applications"): protocol at most 1 year old (so update at least yearly), same limits,
  user accepts the same Conditions of use before access, app says it is an app for the SimpleX network, source reachable from the UI,
  no their branding. Name it "SimpleX network" as compatibility only ([trademark](https://github.com/simplex-chat/simplex-chat/blob/v7.1.10/docs/TRADEMARK.md)).
## Pinning
- Shim binds (text as UTF-8 bytes): `chat_migrate_init`, `chat_send_cmd_retry`, `chat_recv_msg_wait`, `chat_close_store`,
  `chat_encrypt_file`, `chat_decrypt_file`, plus `hs_init_with_rtsopts` ([simplex-api.c](https://github.com/simplex-chat/simplex-chat/blob/v7.1.10/apps/multiplatform/common/src/commonMain/cpp/android/simplex-api.c)).
- Do not use their `libapp-lib.so` (it forces class `chat.simplex.common.platform.CoreKt`).
- Breakage: C functions changed once in 6.0 to 7.1.10 where it matters (`chat_send_cmd` -> `..._retry`, 6.4); others only added.
  JSON moves more: documented commands/types +148/-20, +302/-7 lines 6.5->7.0; about +1000/-17, +860/-29 lines 7.0->7.1; none
  7.1.0->7.1.10. Mostly additions: ignore unknown fields and types, show "unsupported message". DB migrations are one way.
- [bots/api](https://github.com/simplex-chat/simplex-chat/blob/v7.1.10/bots/api/COMMANDS.md) does not cover all we need; the rest comes from `Library/Commands.hs` and their `SimpleXAPI.kt`.
## One process
- No symbol clash: overlap of libsimplex with libgojni and libtdjsonjava is 0 names, it is SYMBOLIC; our shim exports only its 7 JNI
  names. It carries OpenSSL 3.0.10 (2023), which we cannot update.
- Run here (official Linux x86_64 core of the same version): two controllers in one process work; core plus a Go library in either
  load order, 75 s of GC, signals and core calls, no crash; the shim passes under a JVM. Memory (desktop core, Python host): 93 MB at start, 145 with two open
  databases, 216 once connected. Still open for Android: ART, bionic, arm64 (see "Phone test"). Fallback: process `:simplex`.
## Components (beside TelegramSession/TelegramSource)
- `simplex_shim.c` + `SimplexNative.kt`: the C calls above.
- `SxTransport` (like TdTransport): `send(cmd): JSONObject`, one receive thread looping `chatRecvMsgWait`; fake for tests.
- `SimplexSession` per slot: open database, start, profile, conditions, network config, events in order on its own thread.
- `SimplexSource : Source, Searchable`: chats in memory from events; pages on demand. `Accounts` kind SIMPLEX, slots `simplex`..`simplex5`.
- `SimplexLoginActivity`: conditions, display name; "Connect" (paste or scan) and "My address" (link + QR).
- Data flow: screen -> Source -> command -> core -> SMP/XFTP servers; event -> session -> source memory -> `emit` -> list, Notifier.
- Chat key: `@<contactId>`, `#<groupId>`. Message ID: `<chat>/<itemId>`. Persons and folders: the engine registry, as for Telegram.
## Commands
| Need | Command / event |
|---|---|
| Profile, start | `/_create user {..}`, `/set file paths {..}` (also `assets/wallpapers`), `/_files_encrypt on`, `/_start main=on` |
| Conditions | `/_conditions`, `/_accept_conditions` |
| Connect | `/_connect plan <u> <link>`, then `/_connect <u> <link>`; own: `/_address <u>`, `/_connect <u>` (1-time link) |
| Requests | event `receivedContactRequest`; `/_accept <id>`, `/_reject <id>`; auto-accept off |
| Chats, pages | `/_get chats <u> pcc=on {..}`; `/_get chat @id count=50`, `before=<item> count=50`, `search=` |
| Send, reply | `/_send @id json [..]` with `quotedItemId`; `ttl=` for one message |
| Edit, delete | `/_update item`, `/_delete item <ref> <ids> broadcast/internal` (for everyone: 24 h and both allow) |
| React | `/_reaction <ref> <id> on {..}`: only 👍👎😀😂😢❤️🚀✅ |
| Files, voice | `fileSource` in `/_send`; `/freceive <id> encrypt=on`; `rcvFileComplete`, `sndFileCompleteXFTP`. Max 1 GB |
| Voice | content type `voice` with duration, M4A, up to 5 min |
| Groups | join by link, `/_join #id`, `/_members #id`, `/_leave #id`; group events |
| Disappearing | `/_set prefs @id {timedMessages}`; item shows `itemTimed` |
| Receipts | `/_set receipts contacts <u> on`; status `sndSent`, `sndRcvd` (`chatItemsStatusesUpdated`). No read receipts |
| Verify | `/_get code @id`, `/_verify code @id <code>` |
| New items | `newChatItems`, `chatItemUpdated`, `chatItemsDeleted`, `chatItemReaction`, `contactConnected` |
Auto-receive like theirs: images and voice up to 510 KB, video up to 1023 KB; other files on tap.
One database per slot: most commands act only on the *active* profile, and a slot keeps its own key (two controllers: works).
## Storage and keys
- `filesDir/<slot>/` core databases (SQLCipher) and files; `filesDir/<slot>.key`: 32 random bytes as printable text, wrapped by
  `KeystoreWrap` (`DatabaseKey`), handed to `chatMigrateInit(path, key, "yesUp")`.
- Files stay encrypted by the core (key and nonce per file, kept in its database). To view or share: decrypt, reseal with `Vault`
  under `<slot>/media` (the TelegramKept pattern). To send: `chatEncryptFile` into the core's files folder.
- A failed open (wrong key, newer database) stops the slot with words; never delete or recreate on an error.
## Network, privacy
- Set `/_network` from the core's own current configuration, changing only the proxy: private routing stays at the core's
  default. SOCKS off; a switch "Use Tor (Orbot, :9050)" with `socksMode=always`. Tell the core of network changes (`/_network info`).
- Accepting files from unapproved relays shows the IP: ask first (`approved_relays`). Link previews off.
## Background
- No push exists for us; `EngineService` keeps the process, the receive thread holds the server connections (their default mode;
  their own wording: a few percent of battery per day). Not measured by us. No periodic mode in version 1.
- After boot or kill: open and start each slot; `/_app suspend` only for a clean stop.
## A new profile, or moving one in (both in version 1)
One profile cannot run on two devices ([FAQ](https://github.com/simplex-chat/simplex-chat/blob/stable/docs/FAQ.md)). Both ways go through `<slot>.incoming/`, renamed to the slot only at the end.
- **File**: in the old app set a database passphrase if it is random, stop the chat, export. Pigeon takes the file and the passphrase.
- **Link**: their "Migrate to another device" stops the old chat, asks the passphrase, uploads and shows a link or QR. Pigeon makes a
  temporary profile, `/_download info`, `/_download` (not into the core's temp folder: `/_db delete` empties it), then as for a file.
  Upload and download run here; link lifetime not verified.
- Steps: `/_db import` (chat stopped) -> close -> open with their passphrase (the import keeps their key; wrong one: ask again) ->
  `/_db encryption` to our key -> reopen -> `/u`, `/users`, `/_get chats` to show what arrived. The chat is not started at
  all: these answer without it (asked of the desktop core). The copy of the file and the core's `.bak` copies are deleted
  after each step. Files the old app kept unencrypted stay so; the screen says it.
- Then the user confirms: "In the old app I chose delete (or uninstalled it) and will not start it again." Only now `main=on`.
- **Half way**: once re-keyed it goes into the slot at once, marked `moved` and not opened, so that leaving for the old app, a
  turn of the screen or a kill loses nothing; the confirmation removes the mark. Before that anything failing deletes
  `.incoming/`; the old app is untouched and may be started again. After `main=on`, the old app must never run. A database newer than our core: refuse, "update Pigeon".
- Several profiles in the database: all come over, version 1 shows the active one and names the others as not shown.
- If both do run (tried): the one started last takes the queues, the other gets `contactAnotherClient`; of 3 messages sent then,
  none could be read, and the old copy could no longer send. Pigeon stops and warns on that event.
## Backup (version 1)
Pigeon's backup: one passphrase-locked folder of encrypted pieces, daily while charging, one scope per network, no logins or keys.
SimpleX history exists only on the phone.
- (a) readable history in our message pieces: needs a new Kotlin-to-engine export and a second copy; gives reading only. **Not done.**
- (b) **the core's own state sealed with the backup key. Recommended.** Scope per slot, pieces: the archive of `/_db export` (chat
  stopped for the moment of the copy, files folder pointed at an empty one), the slot's database key, and each core file (already
  encrypted) as a content-addressed piece written once. So the databases (2 MB empty-ish, grows with history) are rewritten when
  changed, media only when new. Needs a small "blobs" API in `engine/backup`; same header, passphrase, folder.
- Deleted messages: gone at the next run, as the databases piece is replaced. Disappearing, toggle off (default): export, import
  into a scratch controller, `/_start main=off`, delete the timed items (tried), export that. Toggle on: the copy as it is.
- **After a lost phone the user gets** the identity, contacts, groups, history and files as of the last run (up to a day old).
  Not: what arrived or was sent after it, contacts and groups joined after it. Tried with an old archive: history reads; a message
  that waited on the server is lost and sending is refused until `/_sync`; after `/_sync` (contact online) both directions work.
  Not tried: groups, or a contact whose queue moved since the backup (that chat would likely be dead: connect again).
- Restore: only into an empty slot, never on its own; lands with `main=off`, history readable; "Start using it" asks to confirm the
  old phone is lost or wiped; then `main=on` and automatic `/_sync` where the core reports `contactRatchetSync` required.
- Restoring the same backup onto a phone while the old one works is the two-copies case above. Whoever has the folder and the
  passphrase can take over the identity: the Backup screen says so.
As built (2026-12-26): the manifest of a scope is written last and names the profile, so another profile in the same account
is refused, not written over; a restored profile keeps writing to the scope it came from. Restore asks the passphrase again.
Before `main=off` (the copy that is cleaned, and a restored profile) the core is pointed at a proxy that is not there. With the
toggle off the run is refused for a database with several profiles, replies that quote a disappearing message are left out too,
and only files the remaining messages refer to are stored. The backup says whether the account used Tor; the restored screen shows it and has the switch, applied before `main=on`. A profile
turned down on purpose (another profile's backup, several profiles) does not count as a failed run.
Messages are read with `/_get items` (all chats and group threads;
`Library/Commands.hs` and `Store/Messages.hs` at v7.1.10, not in the fixtures). Tried on the Linux x86_64 build of the same core (2026-12-30,
`scripts/simplex-core/`, throwaway profiles, public servers): stop, export, start, three times, with messages both ways and
a message sent during the stop arriving after it; the cleanup (import, `main=off`, delete, export), a restore of its
result, `main=on` and messages both ways. Not tried: Android or arm64, files and media, groups, a large history, several
profiles, Tor, a restore of an old backup by these scripts. Deleted text is not left in the database pages: the core sets
`secure_delete` and full `auto_vacuum` (simplexmq `Store/SQLite.hs`).

## Merged threads, errors, what the user sees
- A SimpleX chat can be linked to a person like any other; replies say "via SimpleX"; the encrypted line says end-to-end.
- Errors: command error -> exception in words, never the command text; no message logging; no automatic resend.
- Screens: Settings > Accounts > Add SimpleX: conditions, then "New profile", "Move from a file", "Move by link"; own QR and "Connect
  with a link"; requests, chats and thread as now; "Verify security code"; disappearing timer; a state line when stopped; source link.
## Left out of version 1
Calls (an incoming one shows as a line), group creation and admin, channels, incognito, hidden profiles, stickers, live messages, desktop linking, own servers, periodic mode, moving a profile out.
## Work items (parallel after 1)
0. Done (`w-simplex`): fetch script, shim, `SimplexNative`, gradle wiring, fixtures `androidTest/assets/simplex`, device test.
1. `SxTransport`, JSON models, fake transport from the fixtures.  2. Session, setup screens, conditions, network config.
3. Source: chats, pages, send, reply, edit, delete, react, search, receipts.  4. Files and voice with Vault.
5. Groups, disappearing, verification.  6. Move in (file, link).  7. Backup blobs (engine) + restore screen.
8. Accounts/Settings, service, notifications, merged threads, licence screen.
## Phone test (not on the emulator: no x86_64 core)
A debug build under its own app id (`applicationIdSuffix .sxspike`, so the installed Pigeon is untouched), arm64 phone, run only
`SimplexDeviceTest`: loads Go engine, TDLib and core in one process, two throwaway profiles in two databases, connects them over
the public servers, 20 messages each way, prints memory; then uninstall. Passes = one process is settled. About 5 minutes.
It does not answer battery (needs a day with a real profile) or behaviour after Android kills the app.
## Risks and not verified
Risks: GHC beside Go on ART; size, RAM, battery; old bundled OpenSSL; JSON drift; one-way DB migrations; a restored old backup loses
messages and may need reconnecting; changed server rules; no real-core test on our emulator. Not verified: anything on Android or
arm64, groups, voice, one-time links, Tor, queue rotation after a backup, link expiry, `main=off` on the wire, their `.asc`, signer
against a second source, a nix build.
