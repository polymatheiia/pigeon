# Milestone 3: WhatsApp and Instagram

Date: 2026-12-13. Status: approved by the owner.
Builds on `2026-12-13-unified-messenger-design.md` and the three milestone 2 designs, which
still apply where this is silent.
Items marked **(owner)** are the owner's choices, **(agreed)** were proposed and accepted,
**(call)** were decided while writing and are open to change.

## Intent

Bring two WhatsApp accounts and Instagram messages into the same inbox, so that the official
apps are needed only for calls and for what this leaves out **(agreed)**.

## Goals

- On both networks: one-to-one and group chats, text, photos, video, voice and files, new
  chats and notifications, in the same inbox and filters **(agreed)**.
- Two WhatsApp accounts, each chat labelled with its account **(agreed)**.
- Each WhatsApp account is linked on the phone by typing a code into its official app
  **(agreed)**.
- Instagram message requests go to the "Requests" section defined in step 1 of milestone 2
  **(owner)**. Its connector marks them, spam included, and can accept them. Not tried.
- A WhatsApp one-to-one chat goes to Requests when the sender is not in the owner's contacts
  and the owner has never written to them **(owner)**. Where the contact list comes from is
  left to the builder.
- A shared Instagram post or reel shows as a preview that opens in Instagram **(agreed)**.

## Non-goals

WhatsApp Status, channels and communities; Instagram stories and feed **(agreed)**. SMS,
moved to future work **(owner)**. Calls (the official apps stay installed for them).

## Anti-goals

- A WhatsApp number or the Instagram or Facebook account flagged or banned.
- A message sent from the wrong WhatsApp account.
- A disappearing message kept after it should be gone.

## Constraints

- Built and tested against fake data. A real account is linked only with the owner watching.
- One new unofficial login at a time, with two quiet weeks between them: first WhatsApp
  account, second WhatsApp account, then Instagram **(call)**.
- After a warning on any account, that account stops, is not logged in again, and the owner
  decides what happens next.
- The phone is updated only with `adb install -r`.

## Approaches

| Approach | Trade-off |
|---|---|
| **mautrix connectors inside the existing Go engine** | Same pattern as Messenger; each login is an unofficial client |
| Relay the official apps' notifications | Lower risk; cannot send media or start chats. Rejected in the overall design |

The first **(agreed)**.

## Design

- WhatsApp uses mautrix-whatsapp (whatsmeow), one login per account. Pairing by code is in
  whatsmeow (`Client.PairPhone`).
- Instagram uses `pkg/igconnector` from the mautrix-meta version already in the engine. Its
  login takes cookies, so the computer-to-phone cookie transfer is extended to
  instagram.com **(call)**.
- Each account is its own source, with its own state and halt. A stop on one leaves the
  others running.
- The source is chosen by the chat, and the thread shows which account will send **(call)**.
- Media follows step 2: fetched when needed, within the shared 1 GB cache.
- History: what each service hands over at login, then more as the owner scrolls where it
  allows.
- Disappearing messages are deleted here when their time runs out. View-once content shows
  as "open in the official app" **(call)**.
- With an account connected here, message notifications in its official app are turned off
  by the owner; call notifications stay on.

## Testing and passing

- Fake sources cover two accounts of one network side by side, sending from the right one,
  a halt of one account, disappearing messages and shared-post previews.
- Each account passes after its two quiet weeks, with every media kind sent and received at
  least once **(call)**.

## Left to the builder

Account labels, the preview's look, how connectors share the engine and database.

## Unverified

- Neither connector has been run here. mautrix-whatsapp is not yet a dependency, and it is
  not checked that it embeds in the engine as mautrix-meta does.
- How much WhatsApp history arrives at linking.
- The flag risk of each network. It can be reduced, not removed.
