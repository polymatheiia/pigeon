-- v21 -> v22: What a line of the app's own in a thread says, such as "key-changed". Blank for a message.

ALTER TABLE um_message ADD COLUMN notice TEXT NOT NULL DEFAULT '';
