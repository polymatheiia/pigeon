-- v6 -> v7: The name and picture the owner chose for a person

ALTER TABLE um_person ADD COLUMN name TEXT NOT NULL DEFAULT '';
ALTER TABLE um_person ADD COLUMN picture_network TEXT NOT NULL DEFAULT '';
ALTER TABLE um_person ADD COLUMN picture_chat TEXT NOT NULL DEFAULT '';
