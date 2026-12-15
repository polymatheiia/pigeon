-- v0 -> v1: Latest schema

CREATE TABLE um_chat (
	id               TEXT    PRIMARY KEY,
	name             TEXT    NOT NULL,
	preview          TEXT    NOT NULL,
	network          TEXT    NOT NULL,
	account_id       TEXT    NOT NULL,
	is_group         BOOLEAN NOT NULL,
	last_activity_ms BIGINT  NOT NULL
);

CREATE TABLE um_message (
	id           TEXT    PRIMARY KEY,
	chat_id      TEXT    NOT NULL,
	sender_id    TEXT    NOT NULL,
	sender_name  TEXT    NOT NULL,
	body         TEXT    NOT NULL,
	status       TEXT    NOT NULL,
	timestamp_ms BIGINT  NOT NULL,
	from_me      BOOLEAN NOT NULL
);

CREATE INDEX um_message_chat_idx ON um_message (chat_id, timestamp_ms);
