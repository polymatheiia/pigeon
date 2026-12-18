-- v10 -> v11: Scheduled messages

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
