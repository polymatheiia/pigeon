-- v0 -> v6: Latest schema

CREATE TABLE um_chat (
	id               TEXT    PRIMARY KEY,
	name             TEXT    NOT NULL,
	preview          TEXT    NOT NULL,
	network          TEXT    NOT NULL,
	account_id       TEXT    NOT NULL,
	is_group         BOOLEAN NOT NULL,
	last_activity_ms BIGINT  NOT NULL,
	unread           BOOLEAN NOT NULL DEFAULT false,
	request          BOOLEAN NOT NULL DEFAULT false,
	folded_name      TEXT
);

CREATE TABLE um_message (
	id           TEXT    PRIMARY KEY,
	chat_id      TEXT    NOT NULL,
	sender_id    TEXT    NOT NULL,
	sender_name  TEXT    NOT NULL,
	body         TEXT    NOT NULL,
	status       TEXT    NOT NULL,
	timestamp_ms BIGINT  NOT NULL,
	from_me      BOOLEAN NOT NULL,
	folded       TEXT
);

CREATE INDEX um_message_chat_idx ON um_message (chat_id, timestamp_ms);

CREATE TABLE um_media (
	message_id  TEXT   PRIMARY KEY,
	kind        TEXT   NOT NULL,
	name        TEXT   NOT NULL,
	mime        TEXT   NOT NULL,
	size        BIGINT NOT NULL,
	ref         BLOB,
	path        TEXT   NOT NULL,
	used_ms     BIGINT NOT NULL,
	width       BIGINT NOT NULL DEFAULT 0,
	height      BIGINT NOT NULL DEFAULT 0,
	duration_ms BIGINT NOT NULL DEFAULT 0,
	folded_name TEXT
);

CREATE TABLE um_person (id INTEGER PRIMARY KEY);
CREATE TABLE um_person_chat (
	network   TEXT   NOT NULL,
	chat_id   TEXT   NOT NULL,
	person_id BIGINT NOT NULL REFERENCES um_person (id) ON DELETE CASCADE,
	PRIMARY KEY (network, chat_id)
);

CREATE TABLE um_pin (
	network TEXT NOT NULL,
	chat_id TEXT NOT NULL,
	PRIMARY KEY (network, chat_id)
);

CREATE TABLE um_snooze (
	network  TEXT    NOT NULL,
	chat_id  TEXT    NOT NULL,
	until_ms BIGINT  NOT NULL,
	woken    BOOLEAN NOT NULL DEFAULT false,
	reminded BOOLEAN NOT NULL DEFAULT false,
	PRIMARY KEY (network, chat_id)
);

CREATE TABLE um_scheduled (
	id         TEXT    PRIMARY KEY,
	network    TEXT    NOT NULL,
	chat_id    TEXT    NOT NULL,
	body       TEXT    NOT NULL,
	reply_to   TEXT    NOT NULL DEFAULT '',
	send_at_ms BIGINT  NOT NULL,
	state      TEXT    NOT NULL,
	detail     TEXT    NOT NULL DEFAULT '',
	notified   BOOLEAN NOT NULL DEFAULT false,
	created_ms BIGINT  NOT NULL
);
