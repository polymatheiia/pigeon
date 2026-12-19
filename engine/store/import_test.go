package store

import (
	"testing"

	"github.com/stretchr/testify/require"
)

func importMsgs(t *testing.T, s *Store, chat string, msgs ...MessageRow) ImportResult {
	t.Helper()
	for i := range msgs {
		msgs[i].ChatID = chat
	}
	res, err := s.ImportMessages(ctx, chat, msgs)
	require.NoError(t, err)
	return res
}

func TestImportMessagesAddsWhatIsMissingWithTheStoresOwnRules(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "A"}))
	res := importMsgs(t, s, "c1",
		MessageRow{ID: "in", SenderID: "u", SenderName: "U", Body: "Zażółć gęślą", TimestampMS: 10},
		MessageRow{ID: "out", Body: "mine", FromMe: true, TimestampMS: 20, ReplyTo: "in", Edited: true},
		MessageRow{ID: "pic", TimestampMS: 30, Media: &MediaRow{Kind: "photo", Name: "Wakacje.jpg", MIME: "image/jpeg", Size: 4, Width: 2, Height: 3, DurationMS: 5, Path: "/m/pic"}},
	)
	require.Equal(t, ImportResult{Messages: 3, Files: 1}, res)

	got := messages(t, s, "c1")
	require.Len(t, got, 3)
	require.Equal(t, "", got[0].Status, "a received message has no status")
	require.Equal(t, "sent", got[1].Status, "an own message was sent")
	require.True(t, got[1].Edited)
	require.Equal(t, "in", got[1].ReplyToID)
	require.Equal(t, &Media{Kind: "photo", Name: "Wakacje.jpg", MIME: "image/jpeg", Size: 4, Path: "/m/pic", MediaInfo: MediaInfo{Width: 2, Height: 3, DurationMS: 5}}, got[2].Media)

	hits, err := s.Search(ctx, "zazolc", 10)
	require.NoError(t, err)
	require.NotEmpty(t, hits, "the text is found without accents")
	hits, err = s.Search(ctx, "wakacje", 10)
	require.NoError(t, err)
	require.NotEmpty(t, hits, "the file name is found")
	var used int64
	require.NoError(t, s.DB().QueryRow(ctx, "SELECT used_ms FROM um_media WHERE message_id = 'pic'").Scan(&used))
	require.EqualValues(t, 30, used)
	c := chat(t, s, "c1")
	require.EqualValues(t, 30, c.LastActivityMS)
	require.Equal(t, "", c.Preview, "the newest message is a file with no text")
}

func TestImportMessagesNeverOverwritesAndIsIdempotent(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "A"}))
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "live edit", TimestampMS: 10})
	rows := []MessageRow{
		{ID: "m1", Body: "old text", TimestampMS: 10},
		{ID: "m2", Body: "new", TimestampMS: 20, Reactions: []ReactionRow{{EventID: "r1", SenderID: "u", Emoji: "x", TimestampMS: 21}}},
	}
	require.Equal(t, ImportResult{Messages: 1}, importMsgs(t, s, "c1", rows...))
	require.Equal(t, ImportResult{}, importMsgs(t, s, "c1", rows...))
	got := messages(t, s, "c1")
	require.Len(t, got, 2)
	require.Equal(t, "live edit", got[0].Body)
	require.Equal(t, 1, count(t, s, "um_reaction"))
}

func TestImportMessagesTakesBackAMessageUnsentInTheBackup(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "A"}))
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "SECRET", TimestampMS: 10,
		Media: &Media{Kind: "photo", Name: "x.jpg", Path: "/m/live"}})
	_, err := s.SetReaction(ctx, Reaction{EventID: "r", MessageID: "m1", SenderID: "u", Emoji: "x", TimestampMS: 11})
	require.NoError(t, err)

	res, err := s.ImportMessages(ctx, "c1", []MessageRow{{ChatID: "c1", ID: "m1", Body: "SECRET", TimestampMS: 10, Unsent: true,
		Reactions: []ReactionRow{{EventID: "r2", SenderID: "u", Emoji: "y", TimestampMS: 12}}}})
	require.NoError(t, err)
	require.Equal(t, []string{"/m/live"}, res.Orphaned)
	m := messages(t, s, "c1")[0]
	require.True(t, m.Unsent)
	require.Empty(t, m.Body)
	require.Nil(t, m.Media)
	require.Equal(t, 0, count(t, s, "um_reaction"))
	require.Equal(t, "", chat(t, s, "c1").Preview)
}

func TestImportMessagesKeepsAnUnsentMessageEmpty(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "A"}))
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "x", TimestampMS: 10})
	_, _, err := s.MarkUnsent(ctx, "m1")
	require.NoError(t, err)
	res := importMsgs(t, s, "c1", MessageRow{ID: "m1", Body: "x", TimestampMS: 10,
		Media:     &MediaRow{Kind: "photo", Name: "x.jpg", Path: "/m/x"},
		Reactions: []ReactionRow{{EventID: "r", SenderID: "u", Emoji: "y", TimestampMS: 11}}})
	require.Equal(t, ImportResult{}, res)
	m := messages(t, s, "c1")[0]
	require.True(t, m.Unsent)
	require.Empty(t, m.Body)
	require.Nil(t, m.Media, "an unsent message gets no file back")
	require.Equal(t, 0, count(t, s, "um_reaction"))
}

func TestImportMessagesUnsentMessageIsNotThePreview(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "A"}))
	importMsgs(t, s, "c1",
		MessageRow{ID: "m1", Body: "hello", TimestampMS: 5},
		MessageRow{ID: "m2", Body: "taken back", TimestampMS: 9, Unsent: true})
	c := chat(t, s, "c1")
	require.Equal(t, "hello", c.Preview)
	require.EqualValues(t, 9, c.LastActivityMS)
}

func TestImportMessagesFillsAnEmptyFileAndKeepsAFile(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "A"}))
	insert(t, s, Message{ID: "empty", ChatID: "c1", TimestampMS: 1, Media: &Media{Kind: "photo", Name: "a.jpg", Ref: []byte("r")}})
	insert(t, s, Message{ID: "full", ChatID: "c1", TimestampMS: 2, Media: &Media{Kind: "photo", Name: "b.jpg", Path: "/m/live"}})
	res := importMsgs(t, s, "c1",
		MessageRow{ID: "empty", TimestampMS: 1, Media: &MediaRow{Kind: "photo", Name: "a.jpg", Path: "/m/restored-a"}},
		MessageRow{ID: "full", TimestampMS: 2, Media: &MediaRow{Kind: "photo", Name: "b.jpg", Path: "/m/restored-b"}})
	require.Equal(t, ImportResult{}, res)
	a, _, _ := s.Media(ctx, "empty")
	b, _, _ := s.Media(ctx, "full")
	require.Equal(t, "/m/restored-a", a.Path)
	require.Equal(t, []byte("r"), a.Ref, "the network's reference stays")
	require.Equal(t, "/m/live", b.Path)
}

func TestImportMessagesIsAllOrNothing(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "A"}))
	_, err := s.DB().Exec(ctx, "CREATE TRIGGER no_reaction BEFORE INSERT ON um_reaction BEGIN SELECT RAISE(ABORT, 'no'); END")
	require.NoError(t, err)
	_, err = s.ImportMessages(ctx, "c1", []MessageRow{
		{ChatID: "c1", ID: "m1", Body: "a", TimestampMS: 1},
		{ChatID: "c1", ID: "m2", Body: "b", TimestampMS: 2, Reactions: []ReactionRow{{EventID: "r", SenderID: "u", Emoji: "x"}}},
	})
	require.Error(t, err)
	require.Empty(t, messages(t, s, "c1"))
}

func TestImportAppAddsChatsAndOrganisingThatAreMissing(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "Live name", Network: "messenger"}))
	require.NoError(t, s.Pin(ctx, ChatRef{Network: NetworkMessenger, ChatID: "c1"}, true))
	app := ImportApp{
		Chats:   []ChatRow{{ID: "c1", Name: "Old name"}, {ID: "c2", Name: "Łukasz", Network: "messenger", AccountID: "me", IsGroup: true}},
		Pins:    []ChatRef{{Network: NetworkMessenger, ChatID: "c1"}, {Network: NetworkMessenger, ChatID: "c2"}},
		Snoozes: []SnoozeRow{{Network: NetworkMessenger, ChatID: "c2", UntilMS: 50, Woken: true, Reminded: true}},
		Scheduled: []Scheduled{
			{ID: "s1", Network: NetworkMessenger, ChatID: "c2", Body: "b", ReplyTo: "m", SendAtMS: 5, State: StateScheduled, CreatedMS: 1},
			{ID: "s2", Network: NetworkMessenger, ChatID: "c2", Body: "c", SendAtMS: 6, State: StateSending, CreatedMS: 2},
		},
	}
	res, err := s.ImportApp(ctx, app)
	require.NoError(t, err)
	require.Equal(t, ImportResult{Chats: 1}, res)
	require.Equal(t, "Live name", chat(t, s, "c1").Name)
	c2 := chat(t, s, "c2")
	require.True(t, c2.IsGroup)
	require.False(t, hasPerson(t, s, "c2"), "a group chat has no person")
	hits, err := s.Search(ctx, "lukasz", 10)
	require.NoError(t, err)
	require.NotEmpty(t, hits, "the chat name is found without accents")

	o, err := s.Organise(ctx)
	require.NoError(t, err)
	require.Len(t, o.Pinned, 2)
	require.Len(t, o.Snoozed, 1)
	var reminded bool
	require.NoError(t, s.DB().QueryRow(ctx, "SELECT reminded FROM um_snooze WHERE chat_id = 'c2'").Scan(&reminded))
	require.True(t, reminded)
	list, err := s.ScheduledMessages(ctx)
	require.NoError(t, err)
	require.Len(t, list, 2)
	require.Equal(t, "m", list[0].ReplyTo)
	require.Equal(t, StateLate, list[0].State, "a restored message is held: the old phone may still send it")
	require.Equal(t, "restored: check before sending", list[0].Detail)
	require.False(t, list[0].Notified, "the owner is told about it")
	require.Equal(t, StateUnknown, list[1].State, "a send in flight is never sent again")

	res, err = s.ImportApp(ctx, app)
	require.NoError(t, err)
	require.Equal(t, ImportResult{}, res)
	require.Equal(t, 2, count(t, s, "um_scheduled"))
	require.Equal(t, 1, count(t, s, "um_pin"), "the group chat keeps its key")
	require.Equal(t, 1, count(t, s, "um_pin_person"), "c1 has a person")
}

func group(name, picNet, picChat string, refs ...ChatRef) LinkGroup {
	return LinkGroup{Chats: refs, Name: name, PicNetwork: picNet, PicChat: picChat}
}

func TestImportAppRecreatesAGroupOfChatsOnOnePerson(t *testing.T) {
	s := open(t)
	a, b, c := ChatRef{Network: "messenger", ChatID: "c1"}, ChatRef{Network: "telegram", ChatID: "t1"}, ChatRef{Network: "whatsapp", ChatID: "w1"}
	_, err := s.ImportApp(ctx, ImportApp{Groups: []LinkGroup{group("Ania", "telegram", "t1", a, b, c)}})
	require.NoError(t, err)
	pa, fa, _ := s.Person(ctx, a.Network, a.ChatID)
	pb, fb, _ := s.Person(ctx, b.Network, b.ChatID)
	pc, fc, _ := s.Person(ctx, c.Network, c.ChatID)
	require.True(t, fa && fb && fc)
	require.Equal(t, pa, pb)
	require.Equal(t, pa, pc)
	require.Equal(t, PersonProfile{Name: "Ania", Picture: ChatRef{Network: "telegram", ChatID: "t1"}}, personProfile(t, s, pa))
	require.Equal(t, 1, count(t, s, "um_person"))

	_, err = s.ImportApp(ctx, ImportApp{Groups: []LinkGroup{group("Ania", "telegram", "t1", a, b, c)}})
	require.NoError(t, err)
	require.Equal(t, 1, count(t, s, "um_person"))
	require.Equal(t, 3, count(t, s, "um_person_chat"))
}

func personProfile(t *testing.T, s *Store, id int64) PersonProfile {
	t.Helper()
	p, err := s.PersonProfiles(ctx)
	require.NoError(t, err)
	return p[id]
}

func TestImportAppKeepsPlacedChatsAndFillsOnlyAnEmptyProfile(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "A"}))
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c2", Name: "B"}))
	p1, _, _ := s.Person(ctx, NetworkMessenger, "c1")
	p2, _, _ := s.Person(ctx, NetworkMessenger, "c2")
	require.NoError(t, s.SetPersonName(ctx, p1, "Live"))
	c1, c2 := ChatRef{Network: NetworkMessenger, ChatID: "c1"}, ChatRef{Network: NetworkMessenger, ChatID: "c2"}

	// everyone is placed already, on two persons: nothing moves, an empty name is filled, a chosen one stays
	_, err := s.ImportApp(ctx, ImportApp{Groups: []LinkGroup{group("Backup", "telegram", "t9", c1, c2)}})
	require.NoError(t, err)
	got, _, _ := s.Person(ctx, NetworkMessenger, "c2")
	require.Equal(t, p2, got)
	require.Equal(t, 2, count(t, s, "um_person"))
	require.Equal(t, PersonProfile{Name: "Live", Picture: ChatRef{Network: "telegram", ChatID: "t9"}}, personProfile(t, s, p1))

	// only the free chat of a group gets a person; a placed chat is not pulled over
	free := ChatRef{Network: "telegram", ChatID: "t9"}
	_, err = s.ImportApp(ctx, ImportApp{Groups: []LinkGroup{group("Group", "", "", c2, free)}})
	require.NoError(t, err)
	pf, found, _ := s.Person(ctx, free.Network, free.ChatID)
	require.True(t, found)
	got, _, _ = s.Person(ctx, NetworkMessenger, "c2")
	require.Equal(t, p2, got)
	require.NotEqual(t, p2, pf)
}

func TestImportAppIsAllOrNothing(t *testing.T) {
	s := open(t)
	_, err := s.DB().Exec(ctx, "CREATE TRIGGER no_person BEFORE INSERT ON um_person BEGIN SELECT RAISE(ABORT, 'no'); END")
	require.NoError(t, err)
	_, err = s.ImportApp(ctx, ImportApp{
		Chats:  []ChatRow{{ID: "c1", Name: "A"}},
		Groups: []LinkGroup{group("", "", "", ChatRef{Network: "telegram", ChatID: "t1"})}})
	require.Error(t, err)
	require.Empty(t, chats(t, s))
}

// A backup written before pins went by person holds a row for each chat.
func TestImportAppFoldsOldChatKeyedPinsAndSnoozesIntoThePersonAfterTheLinks(t *testing.T) {
	s := open(t)
	a, b, c := ChatRef{Network: "messenger", ChatID: "c1"}, ChatRef{Network: "telegram", ChatID: "t1"}, ChatRef{Network: "whatsapp", ChatID: "w1"}
	solo, loose := ChatRef{Network: "telegram", ChatID: "t5"}, ChatRef{Network: "telegram", ChatID: "t6"}
	_, err := s.ImportApp(ctx, ImportApp{
		Groups: []LinkGroup{group("Ania", "", "", a, b, c), group("", "", "", solo)},
		Pins:   []ChatRef{a, b, c, solo, loose},
		Snoozes: []SnoozeRow{
			{Network: a.Network, ChatID: a.ChatID, UntilMS: 100, Woken: true, Reminded: true},
			{Network: b.Network, ChatID: b.ChatID, UntilMS: 300},
			{Network: loose.Network, ChatID: loose.ChatID, UntilMS: 50},
		},
	})
	require.NoError(t, err)
	p, _, _ := s.Person(ctx, a.Network, a.ChatID)
	got, err := s.OrganiseByPerson(ctx)
	require.NoError(t, err)
	require.Len(t, got.PinnedPeople, 2)
	require.Contains(t, got.PinnedPeople, p)
	require.Equal(t, []ChatRef{loose}, got.Pinned, "a chat the backup gives no person stays by chat")
	require.Equal(t, PersonSnooze{PersonID: p, UntilMS: 300}, got.SnoozedPeople[0], "the later of the person's chats")
	require.Len(t, got.SnoozedPeople, 1)
	require.Len(t, got.Snoozed, 1)
	require.Equal(t, 1, count(t, s, "um_pin"))
	require.Equal(t, 1, count(t, s, "um_snooze"))

	_, err = s.ImportApp(ctx, ImportApp{Pins: []ChatRef{a}, Snoozes: []SnoozeRow{{Network: a.Network, ChatID: a.ChatID, UntilMS: 999}}})
	require.NoError(t, err)
	again, err := s.OrganiseByPerson(ctx)
	require.NoError(t, err)
	require.Equal(t, got, again, "a second import adds nothing and overwrites nothing")
}
