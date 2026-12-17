-- v0 -> v1: Latest schema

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
	user_id TEXT PRIMARY KEY,
	name    TEXT NOT NULL
);
