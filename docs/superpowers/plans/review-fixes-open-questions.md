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
