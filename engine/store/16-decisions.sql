-- v15 -> v16: Scheduled messages are text only: the column for a reply was never used.

ALTER TABLE um_scheduled DROP COLUMN reply_to;
