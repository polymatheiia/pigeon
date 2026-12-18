# Message Actions Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans. Steps use checkbox (`- [ ]`) syntax.

**Goal:** React, quote, edit and unsend from the app on Messenger, WhatsApp, Instagram (the Go engine) and Telegram (TDLib), and follow the same actions by others, as `docs/superpowers/specs/2026-12-13-message-actions-design.md` says. Fakes only.

**Architecture:** Each source reports the current facts about a message (reactions, the message it quotes, edited, unsent, actions allowed now). For the three bridgev2 networks the engine's encrypted database keeps them: a new `um_reaction` table, and `reply_to`, `edited`, `unsent` columns on `um_message`. `localmatrix` records what the portal sends the "matrix" side (reaction events, redactions of reactions, `m.replace` edits, redactions of messages, `m.in_reply_to`). `core.Engine` adds `React`, `Reply` (a send with a target), `Edit`, `Unsend`; each queues the matching Matrix event into bridgev2, waits for its message status, and writes the store only when the network accepted it (so a failure leaves the message as it was). Telegram's facts come from TDLib's message objects through `TelegramSource`; nothing is copied to the engine's database. Android's `Source` gets four actions and `Message` gets the facts; `ThreadActivity` draws them.

**Spec:** `docs/superpowers/specs/2026-12-13-message-actions-design.md`, with `2026-12-13-unified-messenger-design.md`.

**Base:** branch `msg-actions`, from `one-thread` (d6aa0c2).

## Already in the code (checked 2026-12-17, not redone)

- `localmatrix/intent.go`: a Matrix edit event replaces the stored body (`Store.EditMessage`); a redaction deletes the message row and its cached file. Reactions and the reply relation are dropped ("not kept in this milestone"). `refreshPreview` already keeps edited and deleted text out of the chat-list preview.
- `fakenet` emits an edit (`DeliverDecrypted`) only; it has no reaction, remove, or Matrix-side handlers. Capabilities come from the real library: Messenger and Instagram declare reply, edit (5 times, 15 minutes), delete (not for me), reaction (one per person).

## Decisions

- **A redaction of a message is an unsend.** The portal sends one for a remote unsend and for an expiring disappearing message alike, so the two cannot be told apart (open question recorded). Messenger and WhatsApp (`Profile.UnsendLine`, true by default) keep a row with empty body, no media, no reactions and `unsent = 1`; Instagram turns it off and the row is deleted.
- **Actions wait for the network.** `React`, `Edit`, `Unsend` block until the bridge's status for the event arrives (as `Send` stays pending); the store changes after success only. The app shows the action as pending while the call runs.
- **Reaction rows hold the Matrix event ID**, since removing one is a redaction of that event. One reaction per person where the network says so (`ReactionCount`), as the portal enforces.
- **A quote stores only the target's ID**; text is joined in when read. The target unsent: "message unsent". The target missing: "message not loaded".
- **Allowed actions are computed when read** from the chat's capabilities (`reply`, `edit` with count and age, `delete`, `reaction` and allowed emoji) and the message (own, sent, text only for edit).
- **Reaction events:** a new reaction by someone else on the owner's message emits `{type: "reaction", notify: true}`; history and removals emit `{type: "message"}`. No unread mark, no preview or ordering change (`last_activity_ms` untouched).

## Constraints

- Tests first, each new test mutation-checked. One commit per task. Go: `cd engine && go vet ./... && go test ./...` with `GOTMPDIR`/`TMPDIR` in `~/.cache/go-tmp`; rebuild the AAR with `engine/build-aar.sh` after Go changes. Emulator work serialised with `flock $HOME/.cache/emu5556.lock`.
- Shared files (`core/engine.go`, `mobile.go`, `Source.kt`, `EngineApi.kt`, `ThreadActivity.kt`): small additive edits; new code goes in new files (`core/actions.go`, `mobile/actions.go`, `MessageActions.kt`).
- No text of an edited or unsent message may stay in the database, log, notification or preview.

## Tasks

### Go engine

1. **Store: facts** (`04-actions.sql`, `store/actions.go`): `um_reaction`, message columns; `SetReaction`, `RemoveReaction`, `Reactions`, `MarkUnsent`, `SetReplyTo`, edited flag in `EditMessage`; `Message` JSON gains `reactions`, `replyTo`, `edited`, `unsent`. Upgrade test from the v3 schema.
2. **localmatrix: record what the network does:** reactions in and out, reaction removal, reply relation on stored messages, edited mark, unsend (tombstone or delete), notify events.
3. **fakenet: actions:** Matrix-side `HandleMatrixEdit`, `HandleMatrixReaction(Remove)`, `HandleMatrixMessageRemove`, failure switch, record of calls; `DeliverReaction`, `RemoveReaction`, `DeliverEdit`, `DeliverUnsend`, `DeliverReply`.
4. **core: actions** (`core/actions.go`): `React`, `Unreact`, `Reply`, `Edit`, `Unsend`, allowed-action computation, wrong-network guard, `Profile.UnsendLine`; events.
5. **mobile: bindings** (`mobile/actions.go`) and the JSON shape; AAR rebuild.

### Android

6. **Model and API:** `Message` facts, `Source` and `EngineApi` actions, `MessengerSource` mapping, fakes.
7. **Telegram:** facts from TDLib messages, actions through TDLib requests, `FakeTd` support.
8. **Notifications:** silent reaction line; muted and requests show none.
9. **Thread screen:** quote, reactions row, edited mark, long-press menu, swipe to reply, chip rule, unsend confirm, pending and failure states.
10. **Upgrade test and instrumented run** on emulator-5556.
