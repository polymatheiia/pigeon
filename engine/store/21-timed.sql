-- v20 -> v21: The messages that disappear, and when: 0 while the time has not started to run. The bridge keeps its own
-- list, but one it drops with a login, and a restored message is not on it.

CREATE TABLE um_timed (
	message_id TEXT   PRIMARY KEY REFERENCES um_message (id) ON DELETE CASCADE,
	expires_ms BIGINT NOT NULL
);
