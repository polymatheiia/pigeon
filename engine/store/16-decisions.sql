-- v15 -> v16: Scheduled messages are text only: the column for a reply was never used.
-- A chat the owner unlinked stays unlinked after a restart. Not part of the backup.

ALTER TABLE um_scheduled DROP COLUMN reply_to;

CREATE TABLE um_unlinked (
	network TEXT NOT NULL,
	chat_id TEXT NOT NULL,
	PRIMARY KEY (network, chat_id)
);
