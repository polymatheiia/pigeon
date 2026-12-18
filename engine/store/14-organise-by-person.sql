-- v13 -> v14: A pin and a snooze belong to a person, not to each chat of them.
-- A chat with no person (a group, or one nobody linked) keeps the chat-keyed tables.

CREATE TABLE um_pin_person (
	person_id BIGINT PRIMARY KEY REFERENCES um_person (id) ON DELETE CASCADE
);

CREATE TABLE um_snooze_person (
	person_id BIGINT  PRIMARY KEY REFERENCES um_person (id) ON DELETE CASCADE,
	until_ms  BIGINT  NOT NULL,
	woken     BOOLEAN NOT NULL DEFAULT false,
	reminded  BOOLEAN NOT NULL DEFAULT false
);

-- A person is pinned if any chat of them was.
INSERT INTO um_pin_person (person_id)
	SELECT DISTINCT l.person_id FROM um_pin p JOIN um_person_chat l ON l.network = p.network AND l.chat_id = p.chat_id;

-- A person's snooze is the latest of their chats', with the state of that row.
INSERT INTO um_snooze_person (person_id, until_ms, woken, reminded)
	SELECT person_id, until_ms, woken, reminded FROM (
		SELECT l.person_id, s.until_ms, s.woken, s.reminded,
			ROW_NUMBER() OVER (PARTITION BY l.person_id ORDER BY s.until_ms DESC, s.woken DESC, s.reminded DESC, s.network, s.chat_id) AS n
		FROM um_snooze s JOIN um_person_chat l ON l.network = s.network AND l.chat_id = s.chat_id
	) WHERE n = 1;

DELETE FROM um_pin WHERE EXISTS (SELECT 1 FROM um_person_chat l WHERE l.network = um_pin.network AND l.chat_id = um_pin.chat_id);
DELETE FROM um_snooze WHERE EXISTS (SELECT 1 FROM um_person_chat l WHERE l.network = um_snooze.network AND l.chat_id = um_snooze.chat_id);
