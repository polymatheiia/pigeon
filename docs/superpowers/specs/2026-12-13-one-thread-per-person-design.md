# Milestone 4, part 1: one thread per person

Date: 2026-12-13. Status: approved by the owner.
Builds on `2026-12-13-unified-messenger-design.md` and the milestone 2 and 3 designs, which
still apply where this is silent.
Items marked **(owner)** are the owner's choices, **(agreed)** were proposed and accepted,
**(call)** were decided while writing and are open to change.

## Intent

One thread for each person, whichever network they write on. This is the feature no official
app offers, and the owner wants it above all others **(owner)**.

Milestone 4 is built in four parts, each with its own design **(agreed)**: this one, message
actions (reactions, quoted replies, editing, unsending), finding and organising (search,
pin, snooze, scheduled messages), then backup and export.

## Goals

- A linked person has one inbox row and one merged thread, and every message shows its
  network **(owner)**.
- Replies go to the network the person wrote on last, with a chip next to the text box to
  switch **(owner)**. Two WhatsApp accounts are two choices on the chip **(agreed)**.
- The chip does not move while there is a typed draft **(agreed)**.
- The owner links accounts by hand. The app may suggest matches, by phone number and by
  name **(owner)**, and never merges by itself **(agreed)**.
- One notification per person, with reply from the notification **(agreed)**.
- Unlinking at any time **(agreed)**.

## Non-goals

Merging groups **(agreed)**, other switch styles for the chip (later, **(owner)**), linking
channels or bots **(call)**, and everything in parts 2 to 4.

## Anti-goals

- A message sent to the wrong person or on a network other than the one shown.
- Two different people merged without the owner confirming it.
- Messages lost or moved by linking or unlinking.

## Approaches

| Approach | Trade-off |
|---|---|
| **Keep each chat stored separately and combine them when displayed** | Unlinking is lossless and history loading stays per network. The thread has to merge sources |
| Copy messages into one combined conversation | Simple to display; unlinking and history loading become fragile |

The first **(agreed)**.

## Design

### Linking

"Link to person" in a chat's menu, or a suggestion from a list the owner opens. Suggestions
never notify **(agreed)**. A suggestion shows both profile pictures and the latest messages
before it can be accepted **(agreed)**. A dismissed suggestion does not come back **(call)**.
The owner picks which name and picture the person has **(call)**.

Unlinking returns each account to its own chat with its messages intact **(agreed)**.
Linking a chat that sits in Requests also accepts it **(agreed)**.

### Thread

```
Anna                      WhatsApp 2, Messenger
  Messenger  · see you at six?
        WhatsApp 2  · running late
[ WhatsApp 2 v ] [ Message...              ]
```

Messages are ordered by time. Scrolling back loads from whichever chat is behind, so that no
network has a silent gap in what is shown **(call)**. Opening the thread marks every linked
chat shown in it as read, which sends "seen" on each of those networks **(call)**.

### Inbox, unread and mute

A person is unread if any linked chat is. A muted network stays silent for that person while
their other networks notify **(agreed)**. A Telegram chat that is archived drops out of the
merged row but stays in the merged thread **(call)**.

### Notifications

The reply action names its network. A reply goes to the chat named when the owner started
typing, even if a later message on another network updates the notification **(call)**.

### Profile pictures

Added here, though step 2 left them out: suggestions need them and the inbox shows them too.
Each loads only when it is shown on screen **(agreed)**.

## Testing and passing

- Fake sources cover linking and unlinking, both kinds of suggestion, the reply network and
  the draft rule, a notification updated while a reply is being typed, mute on one network,
  and history that loads unevenly.
- The part passes after a week of daily use with at least a few linked people and no message
  sent to the wrong place **(call)**.

## Left to the builder

Screen details within the mockups named in the overall design, how names are compared, table
layout.

## Unverified

- Which networks give out a contact's phone number. Messenger and Instagram are expected not
  to, which would leave number suggestions to WhatsApp and Telegram.
- Whether Android lets an updated notification keep the reply target of a half-typed reply.
  If not, a posted notification keeps its first target until it is dismissed.
