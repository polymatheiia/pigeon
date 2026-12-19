-- v0 -> v2: Latest schema

CREATE TABLE um_mx_room (
	id       TEXT PRIMARY KEY,
	is_group BOOLEAN NOT NULL,
	is_space BOOLEAN NOT NULL
);

CREATE TABLE um_mx_state (
	room_id   TEXT NOT NULL,
	type      TEXT NOT NULL,
	state_key TEXT NOT NULL,
	content   TEXT NOT NULL,
	PRIMARY KEY (room_id, type, state_key)
);

CREATE TABLE um_mx_profile (
	user_id    TEXT PRIMARY KEY,
	name       TEXT NOT NULL,
	avatar_uri TEXT NOT NULL DEFAULT ''
);

-- The picture of a person that the network gave when it met them, by the URI SetAvatarURL was told.
CREATE TABLE um_mx_avatar (
	uri  TEXT PRIMARY KEY,
	data BLOB NOT NULL
);
