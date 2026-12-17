# One thread per person: open questions (chosen option closest to the spec; change freely)

- Suggestions skip message requests: linking accepts a request on the network, so only the owner's manual link does that.
- Names match when equal after removing accents, case and extra spaces; two chats of one network (account) are never suggested to each other.
- Dismissing a suggestion covers every pair of chats the two people have at that moment; a chat added to either later can be suggested again.
- The inbox row's name and preview are those of the person's newest chat that is not archived (the owner's chosen name comes in task 10); a person with only archived chats has no row.
- The reply default is the chat with their newest incoming message, then the most recent chat; archived chats and requests are never the default, requests are not even a choice.
- The bridge may itself download a contact's picture when it first learns the contact; only the engine's own fetch is lazy (shown only), cached for 7 days, and a failed fetch is not repeated for 10 minutes.
- No profile pictures for groups; a one-to-one chat whose network gives no picture is remembered as having none for 7 days.
- Telegram pictures come from TDLib in the app, not from the engine.
- Where persons live: the Messenger engine's store keeps who is who for every network (chats of the other engines and Telegram are linked into it by network and chat ID); each engine still keeps its own messages, so the app merges the thread itself (PersonThread.kt) and the Go PersonMessages and MarkPersonRead are not used by the app.
- The merged thread stops at the chat that reaches back least, counting a chat with nothing older stored as holding it until its network has been asked (spec: no silent gap); the cost is that a thread may show less than a full page at first and fill in on the first pull to the top.
- The app keys media, retries and touches by message ID; two networks that used the same message ID in one person's thread would be confused (Messenger, WhatsApp, Instagram and Telegram IDs differ in form, so none is expected).
- A person row opens the merged thread only when the person has more than one chat; a row with one chat opens that chat as before, and a row that is all Requests opens its newest chat (accept or delete there).
- The Telegram archive: a chat in the archive is kept (flagged archived) for the thread, and hidden from lists, sharing and notifications; Telegram contact numbers come from TDLib's user record and are empty where it gives none; Telegram pictures are not fetched (TDLib file download, not built).
- A person's notification keeps the first message's network as the reply target until it is dismissed or read (the spec's fallback); whether Android keeps a half-typed reply across an update is not tested, as it cannot be on the emulator.
- The person thread's reply chip is shown for every person thread, also with one choice; a chip picked by hand stays until the draft is sent, a typed draft keeps the chip as it was.
- Link to person lists every other one-to-one person (no search box yet); linking two persons merges all their chats, as the engine's LinkChats does.
