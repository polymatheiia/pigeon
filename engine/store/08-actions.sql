-- v7 -> v8: Reactions, quotes, edit marks and unsent messages

ALTER TABLE um_message ADD COLUMN reply_to   TEXT    NOT NULL DEFAULT '';
ALTER TABLE um_message ADD COLUMN reply_gone BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE um_message ADD COLUMN edited     BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE um_message ADD COLUMN unsent     BOOLEAN NOT NULL DEFAULT false;

CREATE TABLE um_reaction (
	event_id     TEXT    PRIMARY KEY,
	message_id   TEXT    NOT NULL,
	chat_id      TEXT    NOT NULL,
	sender_id    TEXT    NOT NULL,
	sender_name  TEXT    NOT NULL,
	emoji        TEXT    NOT NULL,
	from_me      BOOLEAN NOT NULL,
	timestamp_ms BIGINT  NOT NULL
);
CREATE INDEX um_reaction_message_idx ON um_reaction (message_id);
