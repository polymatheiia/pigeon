-- v5 -> v6: Profile pictures, fetched when shown

CREATE TABLE um_picture (
	chat_id    TEXT   PRIMARY KEY,
	path       TEXT   NOT NULL,
	size       BIGINT NOT NULL,
	used_ms    BIGINT NOT NULL,
	fetched_ms BIGINT NOT NULL
);
