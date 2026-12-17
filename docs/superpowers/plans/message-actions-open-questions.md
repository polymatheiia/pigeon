# Open questions, message actions

One line each: the question, the option taken (closest to the spec), and what would change it.

- Unsend or disappearing message? The bridge gives a disappearing message's removal the reason "Message disappeared"; an unsend has none. Taken: that reason removes the row with no line, anything else is an unsend (Messenger and WhatsApp leave a line, Instagram removes it). Verified in the fakes only; the real library is untried.
- Does a late-decrypted message arrive as an edit that looks like a user edit? Taken: an edit that adds the file of a message that had none is not marked "edited"; a late-decrypted text-only message may show "edited" (cannot be told apart without the real library).
- Chat-list preview of a chat whose newest message was unsent: taken: the preview skips unsent lines and shows the newest message that still has text, so no old text and no invented wording lives in the database.
- Reactions on a message from a person who is not a ghost yet (own reaction): the bridge keeps reactions by sender ghost; the fake creates the owner's ghost. Unverified with the real Messenger connector: if the bridge cannot save the reaction, removing it later fails with "target not found".
- Reaction notification for a chat the owner muted or a request: the engine always emits `notify` for a new reaction to the owner's message; the app decides (it already knows muted and request). Taken to keep the engine free of notification policy.
- An action's answer never arrives: taken: after 90 seconds the call fails with "the network did not answer; it may have done it" and the store stays as it was.
