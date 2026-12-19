-- v17 -> v18: A chat read here whose read receipt the network was not yet told of stays so after a restart.
-- Kept on this phone, not part of the backup.

CREATE TABLE um_receipt_owed (
	chat_id TEXT PRIMARY KEY
);
