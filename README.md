<p align="center"><img src="docs/brand/svg/pigeon.svg" alt="Pigeon logo" width="160"></p>

# Pigeon

An Android app that puts Messenger, WhatsApp, Instagram and Telegram into one inbox, with one thread per person across networks, folders, search, pins, snoozes, scheduled messages, encrypted backup and restore.

It is a personal project and is not affiliated with Meta, WhatsApp, Instagram or Telegram. Messenger, WhatsApp and Instagram are reached with unofficial libraries, which may breach those services' terms and can get an account restricted. Use it at your own risk and not with an account you cannot lose.

## Layout

- `engine/` the Go engine (store, networks, backup), built into `engine.aar` with `engine/build-aar.sh`
- `android/` the app (Kotlin)
- `scripts/` login helpers
- `docs/` specs, plans and reviews

## Build

Needs the Android SDK, Go, and `gomobile`. Build the engine first (`engine/build-aar.sh`), then `./gradlew assembleDebug` in `android/`. Telegram needs your own `api_id` and `api_hash` in `local.properties` and a TDLib build (`scripts/build-tdlib.sh`).

## Licence

GNU Affero General Public License v3.0 (see `LICENSE`), because the engine builds on AGPL-licensed bridge code (mautrix).
