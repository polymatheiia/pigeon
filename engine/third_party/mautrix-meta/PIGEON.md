# mautrix-meta, patched for Pigeon

A copy of `go.mau.fi/mautrix-meta` v0.2611.1-0.20261211142633-da2e1c8ec0a3 (`pkg/`, `go.mod`, `go.sum` and the
licences), under its own licence (AGPL-3.0, see `LICENSE` and `LICENSE.exceptions`), changed on 2026-12-23 and 2026-12-24.

What is changed is `pigeon.patch`: the library reads how far each listed chat was read, but keeps it to itself.
`MetaConnector.SetOnThreadReadState` hands it on, so a chat that is unread in Messenger at a first login is unread in
Pigeon too. It requests nothing. The code is in `pkg/connector/readstate.go`, with one field in `connector.go` and one
hook in `handlemeta.go`.

It also drops the news that somebody's encryption key changed. `MetaConnector.SetOnKeyChange` hands that on, so the chat
can say it. The code is in `pkg/connector/keychange.go`, with one field in `connector.go` and one hook in
`handlewhatsapp.go`.

Up to five accounts run in one process, so a little of what upstream keeps for the whole process is changed:

- `pkg/msgconv/mediadl/download.go`: the HTTP client for files is held atomically, since every connector sets it when it
  starts and several start side by side (a data race otherwise).
- `pkg/igconnector`: the slots of the chat backfill are each connector's own, so one Instagram account does not wait for
  another's.
- `pkg/connector/chatinfo.go`: a failed group lookup is logged with the caller's logger, not the process's, so that the
  engine of the account it happened to is the one that reads it.

To take a new upstream version: replace `pkg/`, `go.mod` and `go.sum` with the new ones, run
`patch -p1 < pigeon.patch` here, put the version in `../../go.mod` and in this file, and run `go test ./pkg/connector`
here and `go test ./...` in `engine/`.
