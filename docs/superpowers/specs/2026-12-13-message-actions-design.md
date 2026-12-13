# Milestone 4, part 2: message actions

Date: 2026-12-13. Status: approved by the owner.
Builds on `2026-12-13-unified-messenger-design.md` and the designs for milestones 2, 3 and 4.1,
which still apply where this is silent.
Items marked **(owner)** are the owner's choices, **(agreed)** were proposed and accepted,
**(call)** were decided while writing and are open to change.

## Intent

React, quote, edit and unsend without opening an official app, and see it when others do.

## Goals

- React to a message, and remove or change the reaction **(agreed)**.
- Reply to a specific message, and see what a reply quotes **(agreed)**.
- Edit and unsend your own messages where the network still allows it **(agreed)**.
- An edit or unsend by someone else is followed: the new text marked "edited", or the text
  gone. The old text is not kept **(owner)**.
- A reaction to your message shows in that chat's notification without sound or vibration
  **(owner)**.

All of this applies to Messenger, Telegram, WhatsApp and Instagram, as far as each allows.

## Non-goals

Deleting only for yourself, deleting other people's messages as a group admin, forwarding,
sending a quote of only part of a message, sending custom or paid reactions, edit history
**(call)**.

## Anti-goals

- Unsent or replaced text still readable anywhere in the app: thread, quote, inbox row,
  notification, database or log.
- An action applied to the wrong message, or sent on a network other than the message's.
- An action shown as done when it failed.
- An update that erases the Messenger login on the phone.

## Approaches

| Approach | Trade-off |
|---|---|
| **Each source reports the current facts about a message** | One description for the screen; TDLib stays the only store for Telegram. The app's database has to keep these facts for the other networks |
| One table of actions for all networks | Uniform, but copies what TDLib holds, and the copies can drift |
| A log of actions, replayed to show a message | Keeps replaced text, which the owner ruled out |

The first **(agreed)**. A quote points to the original message and copies no text **(agreed)**.

## Design

### What a source reports

For each message: its reactions (emoji, who, which is yours), the message it replies to,
whether it was edited, whether it was unsent, and which actions are allowed now. The screen
draws these and offers only allowed actions. Rules such as time limits stay in the source.

For Messenger, WhatsApp and Instagram the encrypted database keeps these facts. An edit
replaces the text. An unsend erases the text, media and reactions. Telegram's facts come from
TDLib.

### Screen

```
  | Anna: see you at six?          <- quote, tap to jump to it
  yes, at the station   edited
  [❤️ 1]
```

Swipe a message to reply. Long press opens a row of six reactions with a button for the rest,
then Reply, Copy, Edit and Unsend **(call)**. Unsend asks to confirm **(call)**. Where a chat
limits which reactions can be used, only those are offered. A custom reaction the app cannot
draw shows as a plain placeholder with its count **(call)**. Telegram channel posts and
comments take reactions; News does not **(call)**.

### Sending

An action shows as pending until the network accepts it. If it fails, the message returns to
how it was and says why. Nothing is retried on its own, as with sending a message.

### Merged threads

An action goes to the network of the message it is on. Choosing Reply on a message moves the
network chip to that network, even with a typed draft, and the chip shows the change. While a
reply target is set, switching the chip to another network drops the target **(call)**.

### Unsent messages

Each network's own behaviour is followed **(call)**:

- Messenger and WhatsApp leave a "message unsent" line.
- Telegram and Instagram remove the message with no line.

A quote of an unsent message says "message unsent". A disappearing message that runs out of
time is removed with no line.

### Notifications and inbox

- A reaction to your message adds a line such as `Anna reacted ❤️ to: see you at six` to the
  chat's notification, silently **(owner)**. Muted chats and requests show none.
- It does not mark the chat unread or move it up the inbox **(call)**. Removing the reaction
  removes the line.
- Only new reactions notify, including those caught up after a reconnect, not loaded history.
- An edit or unsend updates any posted notification and inbox row silently **(call)**.

## Testing and passing

- Fake sources cover each action in both directions, a failed action, actions no longer
  allowed, a quote of an edited and of an unsent message, both unsend behaviours, the chip
  rule, and reaction notifications in muted chats and requests.
- A test checks that replaced and unsent text is absent from the database and the log.
- Database upgrade test on a database made on the emulator with the fake network.
- The part passes after a week of daily use with every action tried on each network in use, and
  no action landing in the wrong place **(call)**.

## Left to the builder

Screen details, the reaction picker, table layout, the source interface's exact shape.

## Unverified

- The Messenger library declares replies, reactions (one per person), edits (five, within 15
  minutes) and unsending. None has been tried. The engine today drops reactions and quotes.
- Whether loaded Messenger history carries reactions, quotes and edit marks. Reactions dropped
  so far may not come back.
- Whether the library tells an unsend apart from a disappearing message running out.
- WhatsApp and Instagram limits, and how each official app shows an unsent message.
