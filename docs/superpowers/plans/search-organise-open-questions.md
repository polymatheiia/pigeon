# Open questions, search and organise (one line each: question, option taken)
- Scheduled messages: text only, no reply quoting (message actions are another branch): Schedule refuses a replyTo with ErrNoReplies; the "quoted message unsent" rule is not built.
- Woken (snooze ended, not yet opened) chats sort above pinned ones, so a reminder is not buried; the spec did not say.
- Pins and snoozes are kept by (network, chat) in Messenger's engine store and shared across a person's linked chats; Telegram chats are covered through the same registry.
- A search result opens the chat's own thread (not the merged person thread) and pages back until the found message is shown.
- Telegram scheduled messages are held by Telegram: the app lists them from getChatScheduledMessages, never runs or notifies them itself, and refuses a time under 15 s ahead.
- Telegram scheduling needs a chat the owner may write to; a stopped Telegram session schedules nothing.
