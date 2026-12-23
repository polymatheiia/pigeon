-- v0 -> v22: Latest schema

CREATE TABLE um_chat (
	id               TEXT    PRIMARY KEY,
	name             TEXT    NOT NULL,
	preview          TEXT    NOT NULL,
	network          TEXT    NOT NULL,
	account_id       TEXT    NOT NULL,
	is_group         BOOLEAN NOT NULL,
	last_activity_ms BIGINT  NOT NULL,
	unread           BOOLEAN NOT NULL DEFAULT false,
	request          BOOLEAN NOT NULL DEFAULT false,
	folded_name      TEXT
);

CREATE TABLE um_message (
	id           TEXT    PRIMARY KEY,
	chat_id      TEXT    NOT NULL,
	sender_id    TEXT    NOT NULL,
	sender_name  TEXT    NOT NULL,
	body         TEXT    NOT NULL,
	status       TEXT    NOT NULL,
	timestamp_ms BIGINT  NOT NULL,
	from_me      BOOLEAN NOT NULL,
	reply_to     TEXT    NOT NULL DEFAULT '',
	reply_gone   BOOLEAN NOT NULL DEFAULT false,
	edited       BOOLEAN NOT NULL DEFAULT false,
	unsent       BOOLEAN NOT NULL DEFAULT false,
	folded       TEXT
, notice TEXT NOT NULL DEFAULT ''); -- set out as ALTER TABLE leaves it

CREATE INDEX um_message_chat_idx ON um_message (chat_id, timestamp_ms);
CREATE INDEX um_message_reply_idx ON um_message (reply_to);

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
	duration_ms BIGINT NOT NULL DEFAULT 0,
	folded_name TEXT
);

CREATE TABLE um_person (
	id              INTEGER PRIMARY KEY AUTOINCREMENT,
	name            TEXT    NOT NULL DEFAULT '',
	picture_network TEXT    NOT NULL DEFAULT '',
	picture_chat    TEXT    NOT NULL DEFAULT ''
);
CREATE TABLE um_person_chat (
	network   TEXT   NOT NULL,
	chat_id   TEXT   NOT NULL,
	person_id BIGINT NOT NULL REFERENCES um_person (id) ON DELETE CASCADE,
	PRIMARY KEY (network, chat_id)
);

CREATE TABLE um_dismissed (
	network_a TEXT NOT NULL,
	chat_a    TEXT NOT NULL,
	network_b TEXT NOT NULL,
	chat_b    TEXT NOT NULL,
	PRIMARY KEY (network_a, chat_a, network_b, chat_b)
);

CREATE TABLE um_picture (
	chat_id    TEXT   PRIMARY KEY,
	path       TEXT   NOT NULL,
	size       BIGINT NOT NULL,
	used_ms    BIGINT NOT NULL,
	fetched_ms BIGINT NOT NULL
);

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
CREATE INDEX um_reaction_chat_idx ON um_reaction (chat_id);
CREATE TABLE um_pin (
	network TEXT NOT NULL,
	chat_id TEXT NOT NULL,
	PRIMARY KEY (network, chat_id)
);

CREATE TABLE um_snooze (
	network  TEXT    NOT NULL,
	chat_id  TEXT    NOT NULL,
	until_ms BIGINT  NOT NULL,
	woken    BOOLEAN NOT NULL DEFAULT false,
	reminded BOOLEAN NOT NULL DEFAULT false,
	PRIMARY KEY (network, chat_id)
);

CREATE TABLE um_scheduled (
	id         TEXT    PRIMARY KEY,
	network    TEXT    NOT NULL,
	chat_id    TEXT    NOT NULL,
	body       TEXT    NOT NULL,
	send_at_ms BIGINT  NOT NULL,
	state      TEXT    NOT NULL,
	detail     TEXT    NOT NULL DEFAULT '',
	notified   BOOLEAN NOT NULL DEFAULT false,
	created_ms BIGINT  NOT NULL
);

CREATE TABLE um_backup_tomb (
	kind    TEXT   NOT NULL,
	id      TEXT   NOT NULL,
	chat_id TEXT   NOT NULL,
	ts      BIGINT NOT NULL
);

CREATE TABLE um_backup_state (
	folder_id TEXT NOT NULL,
	logical   TEXT NOT NULL,
	digest    TEXT NOT NULL,
	PRIMARY KEY (folder_id, logical)
);

CREATE TABLE um_pin_person (
	person_id BIGINT PRIMARY KEY REFERENCES um_person (id) ON DELETE CASCADE
);

CREATE TABLE um_snooze_person (
	person_id BIGINT  PRIMARY KEY REFERENCES um_person (id) ON DELETE CASCADE,
	until_ms  BIGINT  NOT NULL,
	woken     BOOLEAN NOT NULL DEFAULT false,
	reminded  BOOLEAN NOT NULL DEFAULT false
);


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

CREATE TABLE um_unlinked (
	network TEXT NOT NULL,
	chat_id TEXT NOT NULL,
	PRIMARY KEY (network, chat_id)
);

CREATE TABLE um_receipt_owed (
	chat_id TEXT PRIMARY KEY
);

CREATE VIRTUAL TABLE um_message_fts USING fts5(text, tokenize = 'unicode61 remove_diacritics 0', prefix = '2 3 4');

CREATE TRIGGER um_message_fts_insert AFTER INSERT ON um_message BEGIN
	INSERT INTO um_message_fts (rowid, text)
		VALUES (new.rowid, COALESCE(new.folded, '') || ' ' || COALESCE((SELECT folded_name FROM um_media WHERE message_id = new.id), ''));
END;

CREATE TRIGGER um_message_fts_update AFTER UPDATE ON um_message WHEN old.folded IS NOT new.folded BEGIN
	DELETE FROM um_message_fts WHERE rowid = old.rowid;
	INSERT INTO um_message_fts (rowid, text)
		VALUES (new.rowid, COALESCE(new.folded, '') || ' ' || COALESCE((SELECT folded_name FROM um_media WHERE message_id = new.id), ''));
END;

CREATE TRIGGER um_message_fts_delete AFTER DELETE ON um_message BEGIN
	DELETE FROM um_message_fts WHERE rowid = old.rowid;
END;

CREATE TRIGGER um_media_fts_insert AFTER INSERT ON um_media BEGIN
	DELETE FROM um_message_fts WHERE rowid = (SELECT rowid FROM um_message WHERE id = new.message_id);
	INSERT INTO um_message_fts (rowid, text)
		SELECT rowid, COALESCE(folded, '') || ' ' || COALESCE(new.folded_name, '') FROM um_message WHERE id = new.message_id;
END;

CREATE TRIGGER um_media_fts_update AFTER UPDATE OF folded_name ON um_media WHEN old.folded_name IS NOT new.folded_name BEGIN
	DELETE FROM um_message_fts WHERE rowid = (SELECT rowid FROM um_message WHERE id = new.message_id);
	INSERT INTO um_message_fts (rowid, text)
		SELECT rowid, COALESCE(folded, '') || ' ' || COALESCE(new.folded_name, '') FROM um_message WHERE id = new.message_id;
END;

CREATE TRIGGER um_media_fts_delete AFTER DELETE ON um_media BEGIN
	DELETE FROM um_message_fts WHERE rowid = (SELECT rowid FROM um_message WHERE id = old.message_id);
	INSERT INTO um_message_fts (rowid, text)
		SELECT rowid, COALESCE(folded, '') || ' ' || '' FROM um_message WHERE id = old.message_id;
END;

CREATE TABLE um_call (
	call_msg         TEXT    PRIMARY KEY,
	call_video       BOOLEAN NOT NULL DEFAULT false,
	call_missed      BOOLEAN NOT NULL DEFAULT false,
	call_incoming    BOOLEAN NOT NULL DEFAULT false,
	call_declined    BOOLEAN NOT NULL DEFAULT false,
	call_duration_ms BIGINT  NOT NULL DEFAULT 0
);

CREATE TRIGGER um_call_gone AFTER DELETE ON um_message BEGIN
	DELETE FROM um_call WHERE call_msg = OLD.id;
END;

CREATE TABLE um_seen (
	chat_id TEXT   PRIMARY KEY,
	seen_ms BIGINT NOT NULL
);

CREATE TABLE um_timed (
	message_id TEXT   PRIMARY KEY REFERENCES um_message (id) ON DELETE CASCADE,
	expires_ms BIGINT NOT NULL
);
