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
