# Calls

Date: 2026-12-13. Status: approved by the owner.
Builds on `2026-12-13-unified-messenger-design.md` (its Calls section) and the later designs,
which still apply where this is silent. Built after everything else **(agreed)**.
Items marked **(owner)** are the owner's choices, **(agreed)** were proposed and accepted,
**(call)** were decided while writing and are open to change.

## Intent

Take and make Telegram calls in this app, so the official Telegram app can be removed. For the
other networks, get to the official app in one tap.

## Goals

- One-to-one Telegram voice and video calls **(owner)**.
- Telegram group calls and group video chats **(owner)**.
- A call button on every person's thread, and missed calls shown there **(agreed)**.

## Non-goals

Calls inside the app for Messenger, WhatsApp or Instagram **(owner)**, calls on the laptop
**(agreed)**, channel live streams, call recording, sharing your screen, managing other people
in a group call **(call)**.

## Anti-goals

- The microphone or camera on without a visible sign that a call is running.
- A call placed to a different person or network from the one shown.
- An incoming Telegram call that neither rings nor shows as missed.

## Approaches

| Approach | Trade-off |
|---|---|
| **ntgcalls, a ready-made library** | Covers one-to-one and group calls, with Android builds; third-party, current release a beta, LGPL-3.0 |
| Telegram's own call code from its Android app | Proven on phones; much more work to extract, build and keep up to date |

ntgcalls **(owner)**, proven by a trial first.

## Design

### Trial first

Before anything else is built, a throwaway app makes a one-to-one voice call and video call
and joins a group video chat: live microphone and camera out, sound and video in. If this
fails, the design returns to the second approach **(agreed)**.

### Telegram calls

TDLib handles setting up and ending a call; ntgcalls carries sound and video.

- An incoming one-to-one call rings full screen, also when locked, and stops if answered on
  another device. It works with the phone's Do Not Disturb.
- During a call: mute, camera on or off and front or back, speaker, headset and Bluetooth,
  hang up. A notification returns to the call.
- A group call or video chat does not ring. The group's thread shows it with a Join button,
  and it can be started from there **(call)**. It shows who is in it, who is speaking, and
  their video or shared screen.
- Muted, snoozed and Requests chats do not ring; the call shows as missed **(call)**.
- Direct connections between callers follow the account's Telegram privacy setting **(call)**.

### Other networks

The call button opens the official app at that person, or as near as that app allows. The
button is labelled with the network it will use, which follows the chip. The official apps
keep call notifications on and message notifications off; the owner sets this once, guided by
the app **(call)**. Incoming and missed calls show in the thread where the network's library
reports them.

## Testing and passing

- A fake call source covers ringing, answering elsewhere, missed calls, muted and snoozed
  chats, and the call button for each network.
- Real calls are tried only once Telegram login on the phone is allowed.
- The part passes after two weeks with every Telegram call ringing or showing as missed, and
  calls of each kind made and received. The official Telegram app is removed only after that
  **(call)**.

## Left to the builder

Call screens, audio routing, how ntgcalls is pinned and packaged.

## Unverified

- ntgcalls has not been built or run here, including phone camera and microphone use.
- Whether it covers Telegram's newer invite-based group calls.
- Whether calls work against Telegram's test servers, which would avoid real accounts during
  development.
- Which official apps can be opened straight at a person, and which report calls to their
  libraries.
