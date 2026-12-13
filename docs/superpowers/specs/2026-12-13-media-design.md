# Milestone 2, step 2: media and new chats

Date: 2026-12-13. Status: approved by the owner.
Builds on `2026-12-13-unified-messenger-design.md` and `2026-12-13-inbox-design.md`
(step 1), which still apply where this is silent.
Items marked **(owner)** are the owner's choices, **(agreed)** were proposed and accepted,
**(call)** were decided while writing and are open to change.

## Intent

Send and receive everything an ordinary chat holds, and start chats, so that the official
Messenger and Telegram apps are not needed for daily use **(owner)**.

## Goals

- See and play photos, video, voice messages and files **(owner)**. Photos and voice load
  when scrolled to; video and files load on tap **(agreed)**.
- Send from the gallery and files, from the camera inside a chat, by recording a voice
  message, and through "Share" in other apps **(owner)**.
- A shared item asks for the chat and then for confirmation before sending **(agreed)**.
- Photos are compressed as the official apps do it; "send as file" keeps the original
  **(agreed)**.
- Find a person by name and start a one-to-one chat, or pick several and create a named
  group **(owner)**.

## Non-goals

Sending stickers and GIFs (received ones show), editing photos, managing an existing group
(members, name, photo), profile pictures, Telegram channels and other step 3 features.

## Anti-goals

- Traffic to Facebook that nothing on screen asked for.
- A shared or recorded item sent to the wrong chat, or sent twice.

## Constraints

- As in step 1: emulator and fake data until the milestone 1 run passes; the phone is
  updated only with `adb install -r`.
- Media stays in the app's private storage, relying on Android's encryption, with no file
  encryption by the app **(owner)**. This ends the engine's rule that no attachment reaches
  the disk in plaintext.
- Media reaches the gallery or another app only when the owner saves or shares it.
- At most 1 GB of cached media, oldest removed first **(agreed)**.
- No media in logs, and no file names or message text in logs.

## Approaches

| Approach | Trade-off |
|---|---|
| **Fetch each file when it is needed** | Little storage and traffic. An old file can be unavailable if the network no longer serves it |
| Download every file as messages arrive | Always there offline; much more storage and traffic, against both anti-goals and priority 1 |

Only the first fits **(agreed)**.

## Design

### Messenger

- The engine keeps a reference to each file, not the file. The library can fetch from such a
  reference (`MetaConnector.Download` in `pkg/connector/directmedia.go`, which also renews
  expired links); `engine/localmatrix` must build and keep the references.
- Sending needs `DownloadMedia` in `engine/localmatrix` to hand the library the local file.
  A sent file is copied into app storage first, so the source can disappear.
- Creating a one-to-one chat makes an encrypted one. Search runs only when submitted.

### Telegram

TDLib does the download, upload, progress and file cache. Its automatic download is turned
off, and its cache is held within the 1 GB shared with Messenger.

### Sources and screens

The source interface from step 1 gains: fetch a file, send a file with its kind, progress,
cancel, search people, create a chat. A failed send stays in the thread with a Retry button
and is never retried on its own. A send cut off by the app dying shows as "unknown", as
text does now.

### Permissions

Camera and microphone are asked for when first used. Files and gallery use Android's
pickers, so no storage permission is needed.

## Messenger groups are not end-to-end encrypted

The library creates an ordinary group thread (`CreateGroup` in `pkg/connector/startchat.go`).
Read from the code, not tried.

| Approach | Trade-off |
|---|---|
| **Create them anyway and say so before creating** | Keeps group creation; Meta can read those groups |
| Leave Messenger group creation out | One unofficial action fewer; new groups need the official app |
| Build encrypted group creation | Not in the library: untested protocol traffic on the account |

The first **(owner)**: the create screen says "not end-to-end encrypted" for a Messenger group.

## Testing and passing

- Fake sources cover each media kind, load on scroll and on tap, the cache limit, share
  confirmation, a failed and an interrupted send, search and group creation.
- Messenger upload, download and chat creation are new actions on the account. Each is tried
  once on the phone with the owner watching, before normal use **(call)**.
- The step passes after a week in which each media kind goes both ways on both networks with
  no account warning **(call)**.

## Left to the builder

Screen details, audio and video formats as each network accepts them, the reference format,
progress display.

## Unverified

- None of the Messenger media or chat creation paths has been run.
- Messages stored before this step kept only a label. Their files may need those messages to
  be loaded again.
- Which audio format makes Messenger and Telegram show a recording as a voice message.
