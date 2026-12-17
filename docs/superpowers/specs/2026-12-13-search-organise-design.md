# Milestone 4, part 3: search, pin, snooze, scheduled messages

Date: 2026-12-13. Status: approved by the owner.
Builds on `2026-12-13-unified-messenger-design.md` and the designs for milestones 2, 3, 4.1 and
4.2, which still apply where this is silent.
Items marked **(owner)** are the owner's choices, **(agreed)** were proposed and accepted,
**(call)** were decided while writing and are open to change.

## Intent

Find a message without remembering which network it was on, and put a chat or a message off
until the right time.

## Goals

- One search over all networks **(agreed)**.
- Pin a person or group to the top of the inbox **(agreed)**.
- Snooze a person or group, with a reminder when the time comes **(owner)**.
- Write a message now and have it sent later **(agreed)**.

## Non-goals

Searching inside one chat only, searching News or voice transcripts, loading history in the
background to search it, syncing pins or snoozes with the official apps, repeating scheduled
messages **(call)**.

## Anti-goals

- A scheduled message sent twice, to the wrong person, or on a network other than the one
  chosen.
- A message lost because its chat was snoozed.
- Unsent or replaced text found by search.

## Approaches

| Approach | Trade-off |
|---|---|
| **Search each network's own store** | TDLib searches Telegram; the app's database indexes the rest. Two searches to merge |
| One index for all networks | Uniform results, but a second copy of every Telegram message, kept in step with edits and unsends |

The first **(owner)**.

## Design

### Search

A box at the top of the inbox finds people, groups and message text, newest first, with the
network on each result. Tapping a result opens the thread at that message.

- On Messenger, WhatsApp and Instagram it covers what the phone has loaded. On Telegram it
  also covers older messages held by Telegram's servers **(agreed)**.
- Captions and file names are searched. Channels and archived Telegram chats are included,
  Requests are not **(call)**.
- The app's index ignores letter case and accents, so `zolw` finds `żółw`, and matches the
  beginnings of words **(call)**. Telegram matches its own way.
- Editing or unsending a message updates the index at once.

### Pin

Pinned rows stay at the top, newest first among themselves **(call)**. Pins live only in this
app **(agreed)**. A forum group is pinned or snoozed as a whole **(call)**.

### Snooze

Offered times: later today, tonight, tomorrow morning, next week, or a chosen time **(call)**.
A snoozed row leaves All and Unread and appears under Snoozed. It covers all of a person's
networks **(agreed)** and makes no notification, mentions and reactions included **(call)**.

When the time comes the row returns to the top and reminds once, even with nothing new
**(owner)**. The reminder fires for a muted chat too, because it was asked for **(call)**.
Sending a message there ends the snooze with no reminder **(call)**. If the phone was off, the
row returns and reminds when it is back **(call)**. Snooze lives only in this app.

### Scheduled messages

Long press on Send picks a time. The message goes to the network the chip showed at that
moment. Scheduled messages have their own filter, where each can be edited, moved, cancelled
or sent now **(agreed)**.

- Telegram holds its scheduled messages on its servers and sends them with the phone off
  **(agreed)**.
- On the other networks the phone sends, so it must be on and online **(agreed)**.
- If it can send less than an hour late, it does. Otherwise the message stays unsent and a
  notification asks: send now, move, or delete **(owner)**. A stopped or logged-out network
  counts the same way.
- A send the network refuses is not retried. If the connection drops during a send and the
  result is unknown, the message is not sent again; the app says it may not have gone
  **(call)**.
- A scheduled reply whose quoted message has been unsent waits and asks **(call)**.

## Testing and passing

- Fake sources and a controlled clock cover: merged search results, edits and unsends leaving
  the index, snooze hiding and returning, the reminder after a restart, a scheduled message on
  time, under and over an hour late, after a reboot, with an unknown send result, and on a
  linked person.
- The part passes after a week of daily use with no scheduled message lost, doubled or
  misdirected, and no reminder missed by more than a few minutes **(call)**.

## Left to the builder

Screen details, the index, how timers are set, table layout.

## Unverified

- Whether the encrypted database on the phone supports a full-text index.
- TDLib's search and server scheduling have not been used here.
- Whether /e/OS wakes the app on time for a reminder or a scheduled message while it sleeps.
