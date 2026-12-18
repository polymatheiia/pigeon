-- v8 -> v9: Search index

ALTER TABLE um_chat ADD COLUMN folded_name TEXT;
ALTER TABLE um_message ADD COLUMN folded TEXT;
ALTER TABLE um_media ADD COLUMN folded_name TEXT;
