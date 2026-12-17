-- v1 -> v2: Unread, requests and people

ALTER TABLE um_chat ADD COLUMN unread BOOLEAN NOT NULL DEFAULT false;
ALTER TABLE um_chat ADD COLUMN request BOOLEAN NOT NULL DEFAULT false;

CREATE TABLE um_person (id INTEGER PRIMARY KEY);
CREATE TABLE um_person_chat (
	network   TEXT   NOT NULL,
	chat_id   TEXT   NOT NULL,
	person_id BIGINT NOT NULL REFERENCES um_person (id) ON DELETE CASCADE,
	PRIMARY KEY (network, chat_id)
);

INSERT INTO um_person (id) SELECT rowid FROM um_chat WHERE NOT is_group;
INSERT INTO um_person_chat (network, chat_id, person_id) SELECT 'messenger', id, rowid FROM um_chat WHERE NOT is_group;
