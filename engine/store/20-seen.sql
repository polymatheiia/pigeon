-- v19 -> v20: Up to when a chat was read here although none of its messages are stored, so that the network listing it
-- again does not mark it unread for the same messages. Kept on this phone, not part of the backup.

CREATE TABLE um_seen (
	chat_id TEXT   PRIMARY KEY,
	seen_ms BIGINT NOT NULL
);
