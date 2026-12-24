# mautrix-meta, patched for Pigeon

A copy of `go.mau.fi/mautrix-meta` v0.2611.1-0.20261211142633-da2e1c8ec0a3 (`pkg/`, `go.mod`, `go.sum` and the
licences), under its own licence (AGPL-3.0, see `LICENSE` and `LICENSE.exceptions`), changed on 2026-12-23.

What is changed is `pigeon.patch`: the library reads how far each listed chat was read, but keeps it to itself.
`MetaConnector.SetOnThreadReadState` hands it on, so a chat that is unread in Messenger at a first login is unread in
Pigeon too. It requests nothing. The code is in `pkg/connector/readstate.go`, with one field in `connector.go` and one
hook in `handlemeta.go`.

It also drops the news that somebody's encryption key changed. `MetaConnector.SetOnKeyChange` hands that on, so the chat
can say it. The code is in `pkg/connector/keychange.go`, with one field in `connector.go` and one hook in
`handlewhatsapp.go`.

To take a new upstream version: replace `pkg/`, `go.mod` and `go.sum` with the new ones, run
`patch -p1 < pigeon.patch` here, put the version in `../../go.mod` and in this file, and run `go test ./pkg/connector`
here and `go test ./...` in `engine/`.
