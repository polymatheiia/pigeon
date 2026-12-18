-- v11 -> v12: Indexes for the replies to a message and the reactions in a chat

CREATE INDEX um_message_reply_idx ON um_message (reply_to);
CREATE INDEX um_reaction_chat_idx ON um_reaction (chat_id);
