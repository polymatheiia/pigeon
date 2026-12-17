-- v3 -> v4: A person's ID is never given again

CREATE TABLE um_person_new (id INTEGER PRIMARY KEY AUTOINCREMENT);
CREATE TABLE um_person_chat_new (
	network   TEXT   NOT NULL,
	chat_id   TEXT   NOT NULL,
	person_id BIGINT NOT NULL REFERENCES um_person_new (id) ON DELETE CASCADE,
	PRIMARY KEY (network, chat_id)
);
INSERT INTO um_person_new (id) SELECT id FROM um_person;
INSERT INTO um_person_chat_new SELECT network, chat_id, person_id FROM um_person_chat;
DROP TABLE um_person_chat;
DROP TABLE um_person;
ALTER TABLE um_person_new RENAME TO um_person;
ALTER TABLE um_person_chat_new RENAME TO um_person_chat;
