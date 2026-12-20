-- v18 -> v19: A call in a thread (a missed or ended call, a call that is ringing) is a message with these marks.
-- The line of text stays in the message. Not part of the backup: a restored call is the line of text alone.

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
