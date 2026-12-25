# Matrix accounts

Date: 2026-12-24. Status: approved by the owner.

## Recommendation
Use **matrix-rust-sdk through its Kotlin bindings**, as a `MatrixSource` in Kotlin, the way TDLib is used; no Go bridge connector.
It already has sync, room list, timeline, send queue, search, OAuth and recovery; with mautrix-go we would write those, and the
security-relevant parts (backup upload, key-sharing rules) ourselves. Price: about 49 MB more in the arm64 app (Go: about 4 MB), a fast-moving
API, and only homeservers with simplified sliding sync (MSC4186).

## Comparison
| | mautrix-go client + crypto, in the Go engine | matrix-rust-sdk + Kotlin bindings |
|---|---|---|
| Maturity | v0.34.0 (16 Dec), monthly; used by bridges and gomuks. A protocol library, not a client SDK. Crypto now pure-Go `goolm` by default; I found no audit of it [1][2] | Calls itself production ready; behind Element X [3]. Kotlin AAR 2026.12.22 [4]. No API stability promise seen; breaking releases every few weeks |
| Licence | MPL-2.0 (already linked) | Apache-2.0 (bindings, SDK); JNA is Apache/LGPL. All fit AGPL-3.0 |
| Added size per ABI | +3.6 MB (measured, scratch build of engine + crypto, verification, backup) | `.so` 49.1 MB arm64, 55.2 MB x86_64, stored uncompressed here, plus dex (not measured). Release APK is 188 MB now, so about 300 MB with both ABIs [4] |
| Sliding sync | None in v0.34.0 (source searched); classic `/v3/sync`, slow first sync | Yes, native MSC4186; the room list service is built on it |
| Cross-signing, secret storage | Yes; flows are ours to write | Yes (`recover`, `resetIdentity`) |
| Verification | Emoji (SAS) and QR | Emoji only in the bindings (no QR-verification class in the AAR). QR **sign-in** is there |
| Key backup | Download, encrypt, API calls; **no upload loop**, ours to write | Upload, restore, status |
| Megolm handling | Trust levels, rotation; no history sharing (only a TODO); no dehydrated device creation | Recipient strategy (exclude unverified), history sharing (MSC4268), dehydrated devices |
| Password / SSO / OIDC | Password, token, OAuth calls (since v0.29); UI and storage ours | Password, SSO, OAuth with PKCE and registration |
| Chat list, threads, unread | All ours: state store, gaps, unread, previews, decrypt retries | Room list, timeline, thread list, unread, spaces |
| New code (estimate) | 6-8k lines Go + 2k Kotlin | 3.5-4.5k lines Kotlin, under 100 Go |

Security note: matrix-sdk 0.20.1 (17 Dec 2026) fixed several Critical E2EE bugs, e.g. a malicious server stealing secrets during emoji
verification [5][6]. So: pin a current version and update within days. The newer AAR should contain the fixes (dates and version order only;
not checked commit by commit). vodozemac also had low-severity advisories in 2026 [7]. Not checked: whether goolm/mautrix-go has the same bug classes.

Also seen: Trixnity (Kotlin, Apache-2.0) [8]; not assessed further, its sliding sync and cross-signing state not verified.

## Design
**Components** (new, in `android/.../pigeon/`):
- `MatrixGateway`: our own small interface over the FFI, so tests use a fake, as `FakeTd` does.
- `MatrixSession`: one SDK `Client` per account: build, restore, sync service, session saving, stops. Slots `matrix`, `matrix2`..`matrix5`, added by the owner.
- `MatrixSource : Source`: chats, messages, actions, send, fetch, search, new chat/group, invites. `schedules` and `calls` null.
- `MatrixLoginActivity`: homeserver, then what it offers: password, or the system browser for OAuth/SSO (never a WebView).
- `MatrixVerifyActivity`: verify this login (emoji with another device, or recovery key), set up recovery, verify others.
- `Accounts`, `Networks`, Settings, Notifier, `EngineService`: add the `MATRIX` kind.

**Data flow.** Sync service (in the foreground service) -> room list and timeline diffs -> `SourceEvent` without text -> screens call `Source`.
`Inbox` already tells Messenger's engine about outside chats (`networkChanged`), so person threads, folders, pins and snoozes work as with Telegram.
- Chat list: DMs and groups; invites go to Requests (accept = join, delete = reject and forget); spaces not listed; mute from push rules; unread from the SDK.
- Threads: the app has no thread view. v1 shows thread messages in the room, marked as replies; a reply to one stays in its thread.
- Media: on demand only, the app's cache limit and sealing; SDK auto-download and URL previews off.
- Push without Google: v1 keeps syncing in the existing foreground service, like the other networks. UnifiedPush (needs a distributor such as ntfy, plus `setPusher` and `NotificationClient`) later [9].

**Storage.** `filesDir/<slot>/{store,cache}` = the SDK's SQLite stores with a per-slot passphrase, plus the `added` and `ended` markers.
This encrypts values, not whole files as our adiantum store does; some metadata may stay readable (not verified). Same for the search index: verify.
Decrypted media is written by the SDK as plain files; move into our sealed cache and delete at once.

**Keys.** `<slot>.key` (Keystore-wrapped, as other slots) gives the store passphrase. Access/refresh tokens are saved by us, sealed with it, on every
refresh. The password is never stored. The recovery key is shown once for the owner to keep elsewhere and is never stored or logged.
E2EE keys live in the SDK store and the server's encrypted key backup.

**Backups and logout.** The app's backup takes nothing from Matrix: history is on the server, keys are in key backup. Exception: history whose keys
were never backed up is lost with the phone, so recovery setup is strongly prompted. Logout: warn if this is the last verified device or backup is
off, wait for upload, revoke, delete the slot directory and key.

**Errors and stops.** Token revoked, account deactivated, locked or suspended: write `ended`, stop sync, never log in again by itself. Soft logout:
keep the store, ask to sign in again. Rate limit: follow the server's wait. Offline: SDK backoff, shown as not connected. No sliding sync on the
server: refuse at login, in words. Cannot decrypt: a line "Waiting for the key", retried. Send failure: the message shows failed with retry; a
changed identity of a contact the owner had verified blocks sending until the owner accepts it; anyone else's only shows a line. No tokens, keys or text in logs (SDK log level forced down).

**What the owner sees.** "Add Matrix account" in Accounts; server field; sign-in; "Verify this login" with emoji or recovery key; chats among the
others with a Matrix colour; a shield line on unverified senders; per account: Verification, Key backup, Log out. Switches in Settings, default in brackets:
send read receipts (on; off sends private ones), send typing (off), do not send keys to unverified devices (on).

## Left out of the first version
Calls (a line in the thread only), thread view, spaces UI, polls, stickers/reactions with custom images, location, scheduled send, widgets,
registration inside the app, QR verification, QR sign-in, UnifiedPush, live importing of the old Matrix history into the app backup, room administration.

## Work items
First, one agent, blocking: **0** add the AAR (pinned version, checksum), coroutines and JNA; prove it compiles with our AGP/Kotlin; fix the
`MatrixGateway` interface and fake; a script for a local Synapse (and MAS) test server; measure the APK and store contents.
Then in parallel:
1. Slots and kind: `Accounts`, `Networks`, colours, Accounts screen entries.
2. Session: build, restore, token saving, sync, stops, logout.
3. Login: password, SSO, OAuth, redirect handling.
4. Verification and recovery screens, identity warnings.
5. Chat list: rooms, previews, unread, mute, invites as Requests.
6. Timeline: paging, send, reply, edit, redact, react, read receipts, thread marking, undecryptable lines.
7. Media: fetch, send, voice (OGG/Opus or M4A), cache and sealing.
8. Search, user search, new chat and group (encrypted by default).
9. Notifications and service: notify flag from push rules, reply from notification.
10. Go: accept `matrix*` in people/suggest/folder code, with tests. Docs, licence notices.
Item 2 lands before 5-9 can run against a real server; until then they use the fake. 1-10 touch `Source.kt` little; one agent owns shared files.

## Risks
- Critical fixes and breaking API changes arrive often: one gateway file contains the changes; watch advisories.
- App size; bindings' Kotlin version or JNA not fitting our build (item 0 finds out).
- "Any homeserver" is not met: Synapse (1.114+) and Tuwunel support MSC4186; Continuwuity and Dendrite not verified; it is accepted but not in spec 1.20 [10][11].
- Phone memory and battery with up to five SDK clients beside the Go engines and TDLib (not measured).
- A prebuilt binary from Maven in a public AGPL app: less checkable than our own TDLib build.
- Other clients may refuse an unverified login (Element is moving to that [12]): verification is part of login, not an extra.
- Not verified anywhere here: nothing was run against a server; store encryption coverage; the OAuth client-registration rules of each server.

## Decided by the owner (2026-12-24)
- About 50 MB more on the phone is accepted; x86_64 can be left out of the release APK.
- Only homeservers with simplified sliding sync; the login says so.
- Password and OAuth sign-in both. The login screen is also of use to somebody without an account: a short plain
  explanation, and a way to register in the browser at the server they choose. The app never registers by itself.
- The project's GitHub page may be the web address for OAuth client registration.
- No UnifiedPush in version 1: sync in the foreground service.

## Spike results (2026-12-24)
- sdk-android 2026.12.22 (SDK commit 0b5a3e1, its changelog has the 17 December fixes). Needs Kotlin 2.5.0 (the plugin's
  2.2.10 cannot read it) and, for TLS, rustls-platform-verifier's Kotlin component, copied into the source tree.
- It loads and syncs in the app's process beside the Go engine. `.so`: 49.1 MB arm64, 55.2 MB x86_64.
- With the passphrase, no file the SDK wrote holds a synced message body, room name, room ID or sender ID; without it
  they are in the event-cache and state databases (`MatrixStoreTest`). Media cache and search index: not checked.
- `disableRecovery`, history sharing and UnifiedPush are not used.

## Known limits
- A notification's message is read through a timeline that is closed again. A later edit or deletion in a room that is
  not otherwise open therefore does not change that notification.

## Sources
[1] https://github.com/mautrix/go/releases [2] https://github.com/mautrix/go/blob/main/CHANGELOG.md [3] https://github.com/matrix-org/matrix-rust-sdk
[4] https://repo1.maven.org/maven2/org/matrix/rustcomponents/sdk-android/ and https://github.com/matrix-org/matrix-rust-components-kotlin/releases
[5] https://github.com/matrix-org/matrix-rust-sdk/blob/main/crates/matrix-sdk-crypto/CHANGELOG.md [6] https://github.com/matrix-org/matrix-rust-sdk/security/advisories/GHSA-88h7-52fr-r3r8
[7] https://matrix.org/blog/category/security/ [8] https://matrix.org/sdks/ [9] https://unifiedpush.org/users/gateway/
[10] https://matrix.org/blog/2026/12/17/matrix-v1.20-release/ [11] https://matrix-construct.github.io/tuwunel/development/compliance/msc.html
[12] https://matrix.org/blog/2025/11/exclude-insecure-devices/
