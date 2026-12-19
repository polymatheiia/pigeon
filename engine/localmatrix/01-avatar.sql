-- v1 -> v2: A person's picture, as the network gave it when it met them. Not part of the backup.

ALTER TABLE um_mx_profile ADD COLUMN avatar_uri TEXT NOT NULL DEFAULT '';

CREATE TABLE um_mx_avatar (
	uri  TEXT PRIMARY KEY,
	data BLOB NOT NULL
);
