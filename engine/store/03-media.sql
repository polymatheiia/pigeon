-- v2 -> v3: Media references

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
	duration_ms BIGINT NOT NULL DEFAULT 0
);
