-- v9 -> v10: Pins and snoozes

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
