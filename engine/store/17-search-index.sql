-- v16 -> v17: Search by word beginnings reads an FTS5 index instead of every message (a search on 200 000
-- messages took 250 to 280 ms). One row for each message, with the rowid of the message: its folded text
-- and the folded name of its file. The index is rebuilt from the rows, so it is not part of the backup.

CREATE VIRTUAL TABLE um_message_fts USING fts5(text, tokenize = 'unicode61 remove_diacritics 0', prefix = '2 3 4');

INSERT INTO um_message_fts (rowid, text)
	SELECT m.rowid, COALESCE(m.folded, '') || ' ' || COALESCE(f.folded_name, '')
	FROM um_message m LEFT JOIN um_media f ON f.message_id = m.id;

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
