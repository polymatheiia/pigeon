# Review fixes: questions for the owner

## Item 7 (Go#1): pictures of people the network already named

Done: when `GetUserInfo` answers nothing (nil), `core/picture.go` no longer stores "no picture" for 7 days. It
waits the usual 10 minutes and asks again.

Not done, needs your decision: for a ghost that already has a name, mautrix-meta answers nil even when the
person has a picture. The picture reached the ghost earlier through `Ghost.UpdateAvatar`, which uploads it and
calls `intent.SetAvatarURL`. Our `localmatrix/intent.go:200` makes `SetAvatarURL` do nothing, and keeps no
upload, so the picture is lost and such a person can never show one. Options:

1. Keep what `UploadMedia` receives and let `SetAvatarURL` record the mxc URI on the ghost's profile row
   (`um_mx_profile`), then have `fetchPicture` read it. Needs a schema column and a backup decision.
2. Leave it: people the network named get no picture, only people without a name do.

Which one?

## Batch 2 notes

- Item 13 (And#7), second half: the reply path of a person's thread now checks the reply target and wakes the chat of the
  message it answers. No test could fail first: a reply's message is always one of the person's own, so no UI path reaches a
  chat that is not theirs. Done on the code review alone.
- Item 15 (And#9): a person's thread now starts the chip on a network that has not stopped and obeys the stop of the network the
  reply goes to. Chosen by me: when every network of the person has stopped, the thread keeps the engine's default and shows no
  send box. The halt banner still names only the thread's own network. Is that the banner you want for a person?
- Item 17 (Q#8): `Store.MarkEdited` is no longer used by the engine (only by tests); delete it, or keep it?
