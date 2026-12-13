# Milestone 2, step 3: Telegram extras

Date: 2026-12-13. Status: approved by the owner.
Builds on `2026-12-13-unified-messenger-design.md`, `2026-12-13-inbox-design.md` (step 1)
and `2026-12-13-media-design.md` (step 2), which still apply where this is silent.
Items marked **(owner)** are the owner's choices, **(agreed)** were proposed and accepted,
**(call)** were decided while writing and are open to change.

## Intent

Cover the Telegram features the owner uses beyond ordinary chats, so that the official app
is not needed for daily use **(owner)**: channels and their comments, the News feed, bots,
forum topics, archive and voice transcription.

## Goals

- Channels have their own inbox filter and stay out of All **(owner)**.
- Read and write comments on channel posts **(owner)**.
- A News section, separate from Chats, with Telegram's two tabs: "Added" and "For You"
  **(owner)**.
- Bots: messages, commands and the buttons under messages **(owner)**.
- Forum groups: one inbox row, a topic list with unread counts, read and reply inside a
  topic **(agreed)**.
- Archive and unarchive Telegram chats **(agreed)**.
- Transcribe a voice or video message on request **(agreed)**.

## Non-goals

Mini apps (later, **(owner)**), payments to bots, posting in channels, creating channels,
bots or topics, chat folders, searching inside News, stories, reactions (with the new
features milestone), archive for Messenger, secret chats **(call, except mini apps)**.

## Anti-goals

- A reply that lands in the wrong topic.
- A comment posted under the wrong post.
- A bot button pressed that the owner did not press.
- Telegram told that a post was seen or opened when it was not on screen.
- Traffic that nothing on screen asked for.

## Constraints

- As in steps 1 and 2: emulator and fake data until the milestone 1 run passes; the phone
  is updated only with `adb install -r`.
- Telegram API terms: show sponsored messages where Telegram returns them (channels, chats
  with bots, News); do not tamper with read or view status; do not use Telegram data for AI.

## Approaches

| Approach | Trade-off |
|---|---|
| **TDLib's own feed, topics and transcription** | Behaves like the official app. Needs a TDLib commit that has the News methods |
| Assemble the feed in the app from channel histories | No dependence on those methods, but it cannot provide "For You" |

The first **(agreed)**.

## Design

### Channels

```
[ Chats ]  [ News ]
Chats: [ All ] [ Unread ] [ Channels ]
```

The Channels filter lists the channels in the owner's chat list, with unread counts. They
notify according to their mute setting in Telegram **(agreed)**. A channel can be left from
its own screen **(call)**. The search from step 2 also finds public channels and bots;
joining a channel there puts it in the Channels list **(agreed)**.

### Comments

A post that has comments, in a channel or in News, shows their count and opens them as a
thread under that post, using `getMessageThread` and `getMessageThreadHistory` **(call)**.
Replies from there go to that thread. If Telegram requires joining the discussion group
first, the app asks before joining **(call)**.

### News

- "Added": posts from the channels the owner follows, in time order. "For You": the same
  with recommended channels mixed in **(owner)**.
- News never notifies **(agreed)**.
- What is opened and how long it is viewed is reported only for posts on screen in News
  **(agreed)**.
- Following a channel from News adds it to "Added" only, as the official app does
  **(agreed)**.
- Posts can be marked interesting or not, and interest categories chosen **(call)**.
- Media loads as in step 2.
- If Telegram says the feed is unavailable to the account, News says so **(call)**.

### Bots

Bot chats sit in All like other chats and follow their mute setting **(call)**. Command
menu, reply keyboards and inline buttons work. A button that needs a mini app, a payment or
a login shows "Open in Telegram" **(call)**.

### Forum topics

A notification names the topic, and a reply from it goes to that topic **(agreed)**. A
topic muted in Telegram stays silent **(call)**. Until the topic list has loaded, the group
cannot be replied to **(call)**.

### Archive

Archived chats sit under an "Archived" entry, outside All and Unread. Whether a new message
brings a chat back follows Telegram **(agreed)**.

### Transcription

A button under a Telegram voice or video message, shown where Telegram says the message can
be transcribed. Nothing is transcribed automatically **(agreed)**.

## Testing and passing

- Fake sources cover the filters, both News tabs, what gets reported as viewed, bot
  buttons, topic reply routing from screen and notification, archive and transcription.
- The step passes after a week of daily use on the phone without opening Telegram for
  anything listed under Goals, and with no account warning **(call)**.

## Left to the builder

Screen details, how a post looks in News, how many posts load at once.

## Unverified

- TDLib has not been built or run here. The News methods were read from the public schema
  (`td_api.tl`, master, 2026-12-13).
- Whether the News feed is available to this account through a third-party client, and
  whether Telegram's terms add conditions for showing it.
- Whether a Premium account is sent any sponsored messages.
