-- v12 -> v13: The backup's notes of what the owner deleted, and what it last wrote to each folder.
-- A phone that ran the backup before this has both tables already.

CREATE TABLE IF NOT EXISTS um_backup_tomb (
	kind    TEXT   NOT NULL,
	id      TEXT   NOT NULL,
	chat_id TEXT   NOT NULL,
	ts      BIGINT NOT NULL
);

CREATE TABLE IF NOT EXISTS um_backup_state (
	folder_id TEXT NOT NULL,
	logical   TEXT NOT NULL,
	digest    TEXT NOT NULL,
	PRIMARY KEY (folder_id, logical)
);
