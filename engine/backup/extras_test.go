package backup

import (
	"bytes"
	"slices"
	"testing"

	"unifiedmessenger/engine/store"
)

// extrasSource is a store with one of everything the owner can do besides writing: reactions, a quote,
// an edit, an unsent message, a chosen name and picture, a pin, a snooze, a scheduled message.
func extrasSource(t *testing.T) *env {
	e := newEnv(t)
	e.chat("c1", "Anna")
	e.msg("m1", "c1", "the original", dec2026)
	e.msg("m2", "c1", "a reply", dec2026+1)
	must(t, e.st.SetReplyTo(ctx, "m2", "m1"))
	_, err := e.st.SetReaction(ctx, store.Reaction{EventID: "r1", MessageID: "m1", SenderID: "anna", SenderName: "Anna", Emoji: "👍", TimestampMS: dec2026 + 5})
	must(t, err)
	_, err = e.st.SetReaction(ctx, store.Reaction{EventID: "r2", MessageID: "m1", SenderID: "me", SenderName: "Me", Emoji: "❤", FromMe: true, TimestampMS: dec2026 + 6})
	must(t, err)
	e.msg("m3", "c1", "first draft", dec2026+2)
	must(t, e.st.EditMessage(ctx, "m3", "second draft"))
	must(t, e.st.MarkEdited(ctx, "m3"))
	e.msg("m4", "c1", "SECRET-UNSENT-TEXT", dec2026+3)
	_, err = e.st.SetReaction(ctx, store.Reaction{EventID: "r3", MessageID: "m4", SenderID: "anna", SenderName: "Anna", Emoji: "😂", TimestampMS: dec2026 + 7})
	must(t, err)
	_, _, err = e.st.MarkUnsent(ctx, "m4")
	must(t, err)

	person, err := e.st.LinkChat(ctx, store.NetworkMessenger, "c1", false)
	must(t, err)
	_, err = e.st.LinkChat(ctx, "telegram", "tg9", false)
	must(t, err)
	must(t, e.st.MergePersons(ctx, person, mustPerson(t, e.st, "telegram", "tg9")))
	must(t, e.st.SetPersonName(ctx, person, "Ania"))
	must(t, e.st.SetPersonPicture(ctx, person, store.ChatRef{Network: "telegram", ChatID: "tg9"}))

	must(t, e.st.Pin(ctx, store.ChatRef{Network: store.NetworkMessenger, ChatID: "c1"}, true))
	must(t, e.st.Snooze(ctx, store.ChatRef{Network: store.NetworkMessenger, ChatID: "c1"}, 9_000_000_000_000))
	must(t, e.st.AddScheduled(ctx, store.Scheduled{ID: "s1", Network: store.NetworkMessenger, ChatID: "c1", Body: "later text", ReplyTo: "m1", SendAtMS: 9_100_000_000_000, CreatedMS: 5}))
	must(t, e.st.AddScheduled(ctx, store.Scheduled{ID: "s2", Network: store.NetworkMessenger, ChatID: "c1", Body: "mid-send", SendAtMS: 9_200_000_000_000, CreatedMS: 6}))
	claimed, err := e.st.ClaimScheduled(ctx, "s2")
	must(t, err)
	if !claimed {
		t.Fatal("not claimed")
	}
	e.run(nil)
	return e
}

func mustPerson(t *testing.T, st *store.Store, network, chat string) int64 {
	t.Helper()
	id, found, err := st.Person(ctx, network, chat)
	must(t, err)
	if !found {
		t.Fatalf("%s %s has no person", network, chat)
	}
	return id
}

func TestExtrasRoundTrip(t *testing.T) {
	e := extrasSource(t)
	g := newTarget(t)
	_, err := g.restore(t, e, "correct horse", false)
	must(t, err)

	msgs, err := g.st.Messages(ctx, "c1", 1<<60, "", 50)
	must(t, err)
	msgs, err = g.st.Annotate(ctx, msgs)
	must(t, err)
	by := map[string]store.Message{}
	for _, m := range msgs {
		by[m.ID] = m
	}
	if q := by["m2"].ReplyTo; q == nil || q.MessageID != "m1" || q.Body != "the original" {
		t.Fatalf("quote %+v", by["m2"].ReplyTo)
	}
	got := by["m1"].Reactions
	if len(got) != 2 {
		t.Fatalf("reactions %+v", got)
	}
	for _, r := range got {
		if (r.Emoji == "❤") != r.Mine {
			t.Fatalf("whose reaction: %+v", got)
		}
	}
	if !by["m3"].Edited || by["m3"].Body != "second draft" {
		t.Fatalf("edit %+v", by["m3"])
	}
	if !by["m4"].Unsent || by["m4"].Body != "" || len(by["m4"].Reactions) != 0 {
		t.Fatalf("unsent %+v", by["m4"])
	}
	if count(t, g.st, "um_reaction WHERE message_id = 'm4'") != 0 {
		t.Fatal("a reaction to an unsent message came back")
	}

	p := mustPerson(t, g.st, store.NetworkMessenger, "c1")
	var name, picNet, picChat string
	must(t, g.st.DB().QueryRow(ctx, "SELECT name, picture_network, picture_chat FROM um_person WHERE id = $1", p).Scan(&name, &picNet, &picChat))
	if name != "Ania" || picNet != "telegram" || picChat != "tg9" {
		t.Fatalf("person %q %q %q", name, picNet, picChat)
	}
	if mustPerson(t, g.st, "telegram", "tg9") != p {
		t.Fatal("link lost")
	}

	org, err := g.st.Organise(ctx)
	must(t, err)
	if !slices.Contains(org.Pinned, store.ChatRef{Network: store.NetworkMessenger, ChatID: "c1"}) || len(org.Snoozed) != 2 || org.Snoozed[0].UntilMS != 9_000_000_000_000 {
		t.Fatalf("organise %+v", org)
	}
	list, err := g.st.ScheduledMessages(ctx)
	must(t, err)
	if len(list) != 2 || list[0].ID != "s1" || list[0].Body != "later text" || list[0].ReplyTo != "m1" || list[0].State != store.StateScheduled {
		t.Fatalf("scheduled %+v", list)
	}
	if list[1].ID != "s2" || list[1].State != store.StateUnknown {
		t.Fatalf("a message that was being sent must not be sent again: %+v", list[1])
	}
}

func count(t *testing.T, st *store.Store, from string) (n int) {
	t.Helper()
	must(t, st.DB().QueryRow(ctx, "SELECT COUNT(*) FROM "+from).Scan(&n))
	return
}

func TestExtrasSecondRestoreAddsNothing(t *testing.T) {
	e := extrasSource(t)
	g := newTarget(t)
	_, err := g.restore(t, e, "correct horse", false)
	must(t, err)
	_, err = g.restore(t, e, "correct horse", true)
	must(t, err)
	for table, want := range map[string]int{"um_reaction": 2, "um_pin": 2, "um_snooze": 2, "um_scheduled": 2, "um_person": 1} {
		if n := count(t, g.st, table); n != want {
			t.Errorf("%s has %d, want %d", table, n, want)
		}
	}
}

func TestRestoreKeepsWhatTheOwnerChoseSince(t *testing.T) {
	e := extrasSource(t)
	g := newTarget(t)
	// The phone already has the chat, linked, with another name, and the message still showing its text.
	must(t, g.st.UpsertChat(ctx, store.Chat{ID: "c1", Name: "Anna", Network: "messenger"}))
	_, err := g.st.LinkChat(ctx, store.NetworkMessenger, "c1", false)
	must(t, err)
	must(t, g.st.SetPersonName(ctx, mustPerson(t, g.st, store.NetworkMessenger, "c1"), "Live name"))
	addMsg(t, g.st, "m4", "c1", "SECRET-UNSENT-TEXT", dec2026+3)
	_, err = g.restore(t, e, "correct horse", true)
	must(t, err)
	var name string
	must(t, g.st.DB().QueryRow(ctx, "SELECT name FROM um_person WHERE id = $1", mustPerson(t, g.st, store.NetworkMessenger, "c1")).Scan(&name))
	if name != "Live name" {
		t.Fatalf("the live name was replaced by %q", name)
	}
	msgs, err := g.st.Messages(ctx, "c1", 1<<60, "", 50)
	must(t, err)
	for _, m := range msgs {
		if m.ID == "m4" && m.Body != "" {
			t.Fatalf("a message unsent in the backup still shows %q", m.Body)
		}
	}
}

func TestUnsentLeavesNoOldTextInAnyFile(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "A")
	e.msg("m1", "c1", "SECRET-OLD-TEXT", dec2026)
	e.file("m2", "c1", "SECRET-OLD-PHOTO", dec2026+1)
	e.run(nil)
	if !e.anyFileHolds("SECRET-OLD-TEXT") {
		t.Fatal("the check cannot see text in the folder")
	}
	_, _, err := e.st.MarkUnsent(ctx, "m1")
	must(t, err)
	_, _, err = e.st.MarkUnsent(ctx, "m2")
	must(t, err)
	e.run(nil)
	if e.anyFileHolds("SECRET-OLD-TEXT") || e.anyFileHolds("SECRET-OLD-PHOTO") {
		t.Fatal("an unsent message is still readable in the backup")
	}
	p, _ := e.readMonth("c1", dec2026)
	if len(p.Messages) != 2 || !p.Messages[0].Unsent || p.Messages[0].Body != "" || p.Messages[1].Media != nil {
		t.Fatalf("%+v", p.Messages)
	}
}

// anyFileHolds opens every file in the folder it can and looks for the text.
func (e *env) anyFileHolds(text string) bool {
	e.t.Helper()
	k := e.keys()
	found := false
	for name, sealed := range e.files() {
		if name == HeaderName {
			continue
		}
		if plain, err := k.openBytes(sealed, name); err == nil && bytes.Contains(plain, []byte(text)) {
			found = true
		}
		var buf bytes.Buffer
		if err := k.open(&buf, bytes.NewReader(sealed), name); err == nil && bytes.Contains(buf.Bytes(), []byte(text)) {
			found = true
		}
	}
	return found
}

// coveredTables says, for every table of the store, how a backup treats it. A table that is in neither
// list fails the test: whoever adds one decides whether the owner loses it with the phone.
var coveredTables = map[string]string{
	"um_chat": "chats", "um_message": "messages, quotes, marks", "um_media": "files", "um_person": "chosen name and picture",
	"um_person_chat": "links", "um_reaction": "reactions", "um_pin": "pins", "um_snooze": "snoozes and reminders",
	"um_scheduled": "scheduled messages",
}

var leftOutTables = map[string]string{
	"um_version":      "schema bookkeeping",
	"um_dismissed":    "suggestions turned down: cheap to turn down again",
	"um_picture":      "a cache of pictures the network gives again",
	"um_backup_tomb":  "the backup's own notes",
	"um_backup_state": "the backup's own notes",
	"sqlite_sequence": "bookkeeping",
}

func TestEveryTableIsCoveredOrLeftOutOnPurpose(t *testing.T) {
	st := newStore(t)
	rows, err := st.DB().Query(ctx, "SELECT name FROM sqlite_master WHERE type = 'table' AND name LIKE 'um_%' OR name = 'sqlite_sequence'")
	must(t, err)
	defer rows.Close()
	for rows.Next() {
		var name string
		must(t, rows.Scan(&name))
		_, covered := coveredTables[name]
		_, left := leftOutTables[name]
		if !covered && !left {
			t.Errorf("table %s is neither backed up nor left out on purpose", name)
		}
	}
}

func TestExtrasAreSealed(t *testing.T) {
	e := extrasSource(t)
	for _, text := range []string{"later text", "Ania", "mid-send"} {
		if bytes.Contains(e.allBytes(), []byte(text)) {
			t.Fatalf("%q readable in the folder", text)
		}
		if !e.anyFileHolds(text) {
			t.Fatalf("%q is not in the backup at all", text)
		}
	}
}
