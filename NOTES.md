# Notes

## Milestone 1 live run

- Start date: 2026-12-13 (login from the computer on the M31).
- Passes after two quiet weeks of normal use: 2026-12-27 at the earliest.
- Checked: conversations appear, old encrypted chat loads, `engine.log` has no message text.
- Checked 2026-12-13 (owner's report): a sent message got a reply.
- Checked 2026-12-13 (owner's report): `engine.log` has no text of that send or reply; no warning.

## Milestone 2

- Checked 2026-12-14 on the emulator (debug build, no login): after `kill -9` the process was
  back in 3 s with the service in the foreground.
- Checked 2026-12-14: after a reboot (`svc power reboot`) the service ran without the app being
  opened. `adb reboot` skips the framework shutdown: run seconds after a first launch it lost
  the record of that launch, and Android sends a never-opened app no boot broadcast.
- Not checked here: whether /e/OS keeps the service alive overnight.
