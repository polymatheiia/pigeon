# Sealing the app against assistants on the phone

Owner's decisions (2026-12-24): every window is sealed always, with a switch in Settings; notifications say only
"New message" and the network by default, the rest is switchable in Settings.

## What is built
1. **Windows.** `AppSettings.hideScreens` becomes true by default (a stored choice stays). While it is on, every window of
   the app has FLAG_SECURE: activities, dialogs, and popups (spinner lists, menus) as far as Android lets the app set it.
   Android then gives assistants neither the picture nor the view structure of the window.
2. **Accessibility.** With the same switch, on Android 14 (API 34) and later, the root of every window is
   `accessibilityDataSensitive`: only services that Android knows as accessibility tools (TalkBack) read it. An automation
   agent posing as an accessibility service reads nothing and cannot tap.
3. **Content capture** is off for the app with the same switch (`ContentCaptureManager`), and the assist callbacks give nothing.
4. **Notifications.** `quietNotifications` no longer depends on the app lock: it is true unless the owner turns on "Show
   sender and text in notifications" (the stored key `lockedNotificationText` is kept). Quiet: title "New message" (a
   reaction: "New reaction"), the network's label, no sender, no text, no reply button, no actions; a tap opens the chat.
   The lock-screen switch only matters with the text on, and is disabled otherwise. The ring screen itself keeps the
   caller's name unless the app lock is on; the call's notification is quiet like the others.
5. **Words in Settings**, under Privacy: what the switch does, and what no app can do: protect from the phone's system
   itself or from the other person's phone. Also that Android can forbid automation of an app in the phone's own settings.

## Not built
Detecting whether an assistant is active; that was the other option, and the owner chose "always".
