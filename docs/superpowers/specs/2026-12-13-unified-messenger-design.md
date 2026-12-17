# Unified messenger: design

Date: 2026-12-13. Status: approved by the owner on 2026-12-13, including the assumed items.
Items marked **(owner)** are the owner's own choices. Items marked **(agreed)** were
proposed and then accepted. Items marked **(assumed)** have not been discussed.

## Intent

The owner likes Beeper's one-inbox idea, but Beeper Cloud got their Facebook account
flagged and logged out. They want their own app: logins stay on their own devices, one
merged inbox, and features no official app offers, above all one thread per person.
Fewer apps and a nice interface matter too. Removing trackers is a bonus.

## Priorities (owner)

1. Lowest possible risk of accounts being flagged.
2. Access to all of the owner's Messenger conversations, including encrypted ones.

| Level | Features |
|---|---|
| Must | One merged inbox; reply with text; see and send photos, video, voice messages and files; start a new chat; group chats; reliable, instant notifications; being able to take and make calls (see Calls) |
| Want | Fewer apps; nice interface; reactions, quoted replies, editing, unsending; search across all chats; pin, archive, mute, snooze; laptop |
| Nice | No ads, stories or feed; scheduled messages; own backup or export |
| Maybe one day | Calls inside this app; Viber |
| Dropped | Reading without sending "seen" or "typing" |

**Dealbreaker:** the app must not break when Meta updates its apps.

## Networks

| Network | Engine | Notes |
|---|---|---|
| Facebook Messenger | mautrix-meta | Personal account, encrypted chats and their history |
| Instagram DMs | mautrix-meta | |
| WhatsApp, two accounts | mautrix-whatsapp (whatsmeow) | Linked devices; both official WhatsApp apps stay installed |
| Telegram | TDLib | Owner has Premium and wants its features |
| SMS | Android SMS APIs | Future work (owner) |
| Viber | deferred | No open-source client for a personal account was found |

## Experience

- One thread per person across networks; every message shows its network **(owner)**.
- Replies go to the network the person wrote on last, with a manual switch **(owner)**.
  The switch is a chip next to the text box **(owner)**. Other switch styles (an
  always-visible bar; hidden in the send button with dividers) become options later **(owner)**.
- The chip does not move while there is a typed draft **(agreed)**.
- The owner links accounts into a person by hand. The app may suggest matches by phone
  number and never merges by itself. **(agreed)**
- Group chats stay separate, one per network group **(agreed)**.
- Inbox: one row per person or group, newest first, network labels, pinning, filters for
  unread, snoozed and scheduled. No feed or stories. **(agreed)**
- One notification per person, with reply from the notification **(agreed)**.
- One search over everything the app has loaded, stored on the phone **(agreed)**.
- Snooze applies to the person, so all their networks go quiet until the set time **(agreed)**.
- The phone sends scheduled messages, so it must be on and online then **(agreed)**.

Mockups: `.superpowers/brainstorm/*/content/merged-thread.html` (layout 1) and `inbox.html`.

## Calls (need is the owner's; the method is assumed)

The owner needs calls. No dependable open-source route was found: whatsmeow has no call
audio or video (a third-party add-on is early), Beeper does not offer Messenger calls, and
Messenger calls in mautrix-meta were not researched. So the official apps stay installed
for calls, with their message notifications off and call notifications on. A call button in
a person's thread opens the matching official app. The thread also shows incoming and missed
calls where the engine reports them (not checked).

**Call engine, after everything else (proposed):**
1. Telegram, with Telegram's own tgcalls library or ntgcalls, which ships an Android package.
2. WhatsApp, with meowcaller on top of whatsmeow. It is early, with open inbound-call bugs.
3. Messenger and Instagram: no open-source call library was found. Meta's web pages inside
   the app are an untested experiment, not a plan.

Each official app stays installed until its calls have worked reliably here.

## Message history (owner)

Every conversation appears in the list. Messages and media load as the owner scrolls. Full
background loading is added later, once the accounts have stayed quiet. Until then search
covers only what has been loaded.

## Telegram scope (owner)

Channels, bots, forum topics, archive, voice transcription and news, on top of the must
features. "News" is Telegram's News feed, shown in its own section; the inbox itself still
has no feed **(owner)**. Channels get their own inbox filter so they do not bury people
**(owner)**. Showing channels requires sponsored-message
support under Telegram's terms.

## Testing on real accounts

There are no spare accounts (owner), and none will be created. Development uses recorded
and fake data. Live sessions on real accounts are few, short and run with the owner
watching **(assumed)**.

## Goals

- All must-level features on every network in the table, except Viber.
- Every Messenger conversation appears, encrypted ones included, after entering the PIN.
- Daily messaging without opening the official Messenger, Instagram or Telegram apps.

## Non-goals

Viber, calls inside the app (for now), hiding read or typing status, iOS.
Personal use by the owner only, not published to a store **(assumed)**.

## Anti-goals

- A version that works but gets an account flagged.
- Anything that depends on the internals of the official apps (their UI, databases or builds).
- A merged thread that can send a message to the wrong person.

## Constraints

- Phone: Galaxy M31, /e/OS (Android 16), microG, Magisk. Daily phone **(agreed)**.
  The app must not require root.
- The phone is the hub **(owner)**: logins and the message database live there. The laptop
  (Arch Linux) later sends and receives through the phone, with no network logins of its own.
- No analytics. Message database and logins encrypted on the phone **(agreed)**.
- The app sends no message on its own apart from scheduled ones. Old history loads
  gradually. **(agreed)** Opening a chat marks it read, as official clients do.
- Meta and WhatsApp connections are unofficial clients. The risk of a flag or ban can be
  reduced, not removed, and this may break their terms.
- Telegram API terms: own `api_id`; the name must not include "Telegram" unless preceded by
  "Unofficial"; state that it uses the Telegram API; support sponsored messages if channel
  content is shown; do not tamper with read, typing or online status; do not use Telegram
  data for AI training or deployment. https://core.telegram.org/api/terms
- mautrix bridges are AGPL-licensed. This matters if the app is ever distributed.

## Approaches considered

| Approach | Trade-off |
|---|---|
| Use Beeper with on-device connections | No build, covers Viber; no control over features or interface |
| Inbox over the official apps' notifications | Lowest flag risk; no new chats or media sending, and no history |
| The same plus reading the apps' databases with root | Merged history; breaks when those apps update |
| facebook.com/messages inside the app | Low flag risk; separate tab, not merged |
| Fork a Telegram client and add the other networks | Premium interface for free; awkward to fit other networks in, hard to update |
| **New interface over protocol engines and TDLib** | Full control and all must-level features; unofficial-client flag risk; Telegram Premium screens built one by one |

**Chosen (owner): the last one.**

## Order of work (agreed)

0. **Secure the Facebook account first.** Facebook has suspected it was hacked (owner).
   Milestone 1 starts only after the account is recovered and has had two quiet weeks
   **(assumed)**. Building against fake data can go on meanwhile.
1. **Messenger proof.** Log in from the phone, load the conversation list and encrypted
   history with the PIN, send and receive. This runs on the real account and could trigger a
   flag. If Meta flags it, stop, do not retry the login, and decide with the owner how to go on.
2. **Small inbox** with Messenger and Telegram.
3. **Other networks:** both WhatsApps, Instagram. SMS is future work.
4. **New features** on top, then the laptop.

The data model must support one person with several network identities from milestone 2,
even though the merging features come later.

## Calls made after review (assumed, open to change)

- **Protocol breakage:** an outage of a few days on one network is acceptable. Engine
  updates are manual rebuilds. The official app is the fallback meanwhile.
- **Passing milestone 1:** encrypted history loads, send and receive work, and two weeks
  pass with no warning, checkpoint or forced logout.
- **Same engine as Beeper:** Beeper maintains the mautrix bridges, so the difference from
  the Cloud setup that got flagged is mainly that the connection runs from the owner's own
  phone and network. Milestone 1 tests whether that is enough.

## Left to the builder

Language and UI toolkit (a Go engine under a native Android interface is expected, as in the
owner's `~/proton-mail-client`), how the mautrix connectors are embedded without a server,
storage, background connection strategy, login screens (prefer an in-app login over pasted
cookies), visual style beyond the chosen layout, the laptop client and its link to the phone,
and the app's name.

## Unverified

- mautrix-meta's changelog lists encrypted history backfill in v26.10 and v26.11. It has not
  been run, and it is not confirmed that v26.11 is released.
- Nobody has checked that the mautrix connectors run inside an Android app.
- Flag risk from a phone-hosted client is a judgement, not a measurement.
