-- v14 -> v15: Folders: named groups of people shown as tabs above the inbox.
-- A person is in a folder by hand (a row with excluded false) or by the folder's rules;
-- a row with excluded true keeps a person out of a folder whose rules would take them in.

CREATE TABLE um_folder (
	id       INTEGER PRIMARY KEY AUTOINCREMENT,
	name     TEXT    NOT NULL,
	icon     TEXT    NOT NULL DEFAULT '',
	position INTEGER NOT NULL,
	rules    TEXT    NOT NULL DEFAULT '{}'
);

CREATE TABLE um_folder_person (
	folder_id BIGINT  NOT NULL REFERENCES um_folder (id) ON DELETE CASCADE,
	person_id BIGINT  NOT NULL REFERENCES um_person (id) ON DELETE CASCADE,
	excluded  BOOLEAN NOT NULL DEFAULT false,
	PRIMARY KEY (folder_id, person_id)
);

-- A chat with no person (a group, or a chat nobody linked) is in a folder by its own key, as with um_pin.
-- Linking it to a person folds these rows into the person's.
CREATE TABLE um_folder_chat (
	folder_id BIGINT  NOT NULL REFERENCES um_folder (id) ON DELETE CASCADE,
	network   TEXT    NOT NULL,
	chat_id   TEXT    NOT NULL,
	excluded  BOOLEAN NOT NULL DEFAULT false,
	PRIMARY KEY (folder_id, network, chat_id)
);
