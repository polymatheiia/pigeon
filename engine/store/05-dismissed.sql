-- v4 -> v5: Link suggestions the owner turned down

CREATE TABLE um_dismissed (
	network_a TEXT NOT NULL,
	chat_a    TEXT NOT NULL,
	network_b TEXT NOT NULL,
	chat_b    TEXT NOT NULL,
	PRIMARY KEY (network_a, chat_a, network_b, chat_b)
);
