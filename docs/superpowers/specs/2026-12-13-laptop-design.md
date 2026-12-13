# Laptop app

Date: 2026-12-13. Status: approved by the owner.
Builds on `2026-12-13-unified-messenger-design.md` and the designs for milestones 2 to 4, which
still apply where this is silent.
Items marked **(owner)** are the owner's choices, **(agreed)** were proposed and accepted,
**(call)** were decided while writing and are open to change.

## Intent

Use the inbox from the laptop, with the phone left in another room. The phone stays the hub:
logins and the message database live there **(owner)**.

## Goals

- Everything the phone's inbox does: read, reply, media and files, message actions, search,
  pin, snooze and scheduled messages **(owner)**.
- Desktop notifications.
- Recent messages readable when the phone cannot be reached **(owner)**.

## Non-goals

Network logins on the laptop, linking people and backup settings **(agreed)**, writing or
queuing messages while the phone is unreachable **(agreed)**, calls, a second laptop, other
operating systems than Linux, a server in between **(call)**.

## Anti-goals

- Anything other than the paired laptop reading or sending through the phone.
- A message sent twice, or to a chat other than the one shown.
- Unsent or replaced text still on the laptop after it has reconnected.

## Approaches

| Approach | Trade-off |
|---|---|
| Background program on the laptop serving a local page | Reuses the browser; notifications without a window |
| Page served by the phone | Nothing to install; certificate warnings, notifications only while the tab is open |
| **Desktop app** | Fits the desktop best; a second interface to build and maintain |

The desktop app **(owner)**.

## Design

### The app

Kotlin with Compose Desktop **(call)**: the Android app's language, so message types and logic
can be shared. The phone's screens are not reused. It keeps running when the window is closed,
so notifications still arrive.

### Pairing and link

The phone shows a one-time code that is entered on the laptop. Pairing exchanges keys, using
an established method so that a short code cannot be guessed by someone listening. After
that the link is encrypted, both sides prove who they are, and the phone refuses everyone
else. It works on the home network and over Tailscale. The phone can unpair the laptop at
any time **(call)**.

### What the laptop does

The phone does the work: the laptop asks, the phone sends to the network. Scheduled messages
and snoozes stay on the phone. A message whose result is unknown, because the link dropped,
is not sent again on its own; the laptop asks the phone what happened when it reconnects.

Files can be dragged in or pasted, and voice messages recorded **(call)**. View-once content
is opened on the phone only **(call)**.

### Notifications

The laptop and the phone both notify. Reading on one clears the notification on the other
**(call)**. Muted, snoozed and request chats behave as on the phone.

### When the phone is unreachable

The app says so, shows the last 30 days of messages and lets you read them. Nothing can be
sent, changed or marked read. The copy holds text, and media already opened on the laptop
**(call)**. It is encrypted, with the key in the desktop keyring.

On reconnect the laptop applies edits, unsends and deletions before showing the chats.
Disappearing messages are removed by the laptop's own clock, connected or not. Unpairing
erases the copy at the laptop's next contact. A lost laptop that never connects again keeps
its encrypted copy **(call)**.

## Testing and passing

- The emulator with fake data and the laptop app cover pairing, a wrong code, an unpaired and
  a removed laptop being refused, every action, a link dropped during a send, offline reading,
  and edits and unsends applied on reconnect.
- It passes after a week of daily use with no message lost, doubled or misdirected **(call)**.

## Left to the builder

The protocol, the pairing method (an established one, not hand-written), screen layout,
packaging for Arch Linux.

## Unverified

- Whether the Compose Desktop tray icon and notifications work under Wayland with the
  owner's desktop. The tray is the more doubtful of the two.
- Whether /e/OS keeps the phone reachable while it sleeps.
