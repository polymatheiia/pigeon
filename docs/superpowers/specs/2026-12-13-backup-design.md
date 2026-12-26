# Milestone 4, part 4: backup and restore

Date: 2026-12-13. Status: approved by the owner.
Builds on `2026-12-13-unified-messenger-design.md` and the designs for milestones 2, 3 and 4,
which still apply where this is silent.
Items marked **(owner)** are the owner's choices, **(agreed)** were proposed and accepted,
**(call)** were decided while writing and are open to change.

## Intent

Get chats back after losing or wiping the phone **(owner)**. History stays mainly with the
networks themselves, and there is no server of this app's **(owner)**. The backup covers what
the networks may not give back.

## Goals

- Messages, media and what only this app holds (linked people, pins, snoozes, scheduled
  messages, settings) come back on a new or wiped phone **(owner)**.
- The backup is made without being remembered **(owner)**.
- The files can be kept off the phone on the owner's own machine **(agreed)**.

## Non-goals

A server, built-in cloud upload, readable export (HTML, text), moving logins, copying
Telegram messages or media, two phones sharing one backup folder **(call)**.

## Anti-goals

- A login, session key or database key in the backup. One exception, approved by the owner: a SimpleX profile and the key to
  its database, sealed with the backup key (`2026-12-24-simplex-design.md`, "Backup").
- Restoring or backing up causes a message to be sent.
- A new or empty install damages the existing backup.
- Unsent or replaced text still in the backup after the next run.

## Constraints

Nothing extra is downloaded from a network for the backup **(agreed)**. It holds what the
phone has loaded. Disappearing and view-once content is left out **(agreed)**.

## Approaches

| Approach | Trade-off |
|---|---|
| Copy the app's databases | Little code, but carries the logins. Ruled out |
| One encrypted file, rewritten daily | No stale pieces; grows large and is copied whole each time |
| **A folder of encrypted pieces** | Each run writes only changes; more bookkeeping |

The folder **(owner)**.

## Design

### Making it

The owner picks a folder on the phone and sets a passphrase. The app writes there once a day
while charging, and on "Back up now" **(owner)**. Syncthing or any other tool can copy the
folder away.

- Messages go in one piece per chat per month. Each media file is saved once.
- App-only data goes in its own piece, including the Telegram links, pins and snoozes.
- An edit or unsend rewrites the affected piece and deletes unsent media.
- A piece is written completely or not at all.
- Content is removed from the backup only because it was edited, unsent or deleted, never
  because the app does not have it **(call)**.
- Requests are not included **(call)**.

### Encryption

Everything is encrypted and file names tell nothing about their content. The key comes from
the passphrase through a slow derivation and is kept protected by Android, so daily runs do
not ask. A lost passphrase cannot be recovered. Android's own cloud backup of the app stays
off **(call)**.

### Restoring

On a fresh install, choose the folder and enter the passphrase. Chats appear at once and can
be read before any login **(call)**. After logging in to a network, what it returns is merged
with the restored messages, with no message shown twice.

Restored scheduled messages are never sent on their own: each asks, because it may have gone
out after the backup was made **(call)**. A damaged or missing piece is reported, and the
rest is restored.

### Knowing it works

The settings show when the last backup finished. After three days without one, a
notification says so **(call)**.

## Testing and passing

- Restore on a wiped emulator with the fake network: everything listed under Goals returns,
  and a later sync adds nothing twice.
- Tests check that no login data is in the files, that unsent text leaves them, that an empty
  install changes nothing in an existing folder, that an interrupted run leaves the last
  backup usable, and that a wrong passphrase reveals nothing.
- The part passes after a week of daily backups on the phone and one successful restore from
  a copy of them, on the emulator **(call)**.

## Left to the builder

File format, encryption library (an established one, not hand-written), screen details.

## Unverified

- Whether message ids stay the same after a new login, which the merge depends on.
- How much history each network returns to a new login. WhatsApp is expected to return the
  least.
- A sync tool that keeps old versions of files will keep unsent text in them. The app cannot
  control this.
