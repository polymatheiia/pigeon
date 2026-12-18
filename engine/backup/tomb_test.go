package backup

import (
	"testing"

	"unifiedmessenger/engine/store"
)

func addMsg(t *testing.T, st *store.Store, id, chat, body string, ts int64) {
	t.Helper()
	_, err := st.UpsertMessage(ctx, store.Message{ID: id, ChatID: chat, Body: body, Status: "sent", TimestampMS: ts})
	must(t, err)
}

func TestTombsNoteDeletesNotEdits(t *testing.T) {
	st := newStore(t)
	addMsg(t, st, "m1", "c1", "hello", 1000)
	addMsg(t, st, "m2", "c1", "world", 2000)
	must(t, st.EditMessage(ctx, "m1", "edited"))
	if got, _ := tombs(ctx, st); len(got) != 0 {
		t.Fatalf("an edit made a note: %v", got)
	}
	_, err := st.DeleteMessage(ctx, "m2")
	must(t, err)
	got, _ := tombs(ctx, st)
	if len(got) != 1 || got[0] != (tomb{"msg", "m2", "c1", 2000}) {
		t.Fatalf("notes %v", got)
	}
}

func TestTombsNoteChatDelete(t *testing.T) {
	st := newStore(t)
	must(t, st.UpsertChat(ctx, store.Chat{ID: "c1", Name: "A"}))
	addMsg(t, st, "m1", "c1", "x", 1)
	_, err := st.DeleteChat(ctx, "c1")
	must(t, err)
	got, _ := tombs(ctx, st)
	var chat bool
	for _, g := range got {
		chat = chat || g.Kind == "chat" && g.ID == "c1"
	}
	if !chat {
		t.Fatalf("no chat note: %v", got)
	}
}

func TestClearTombsKeepsNewer(t *testing.T) {
	st := newStore(t)
	addMsg(t, st, "m1", "c1", "x", 1)
	addMsg(t, st, "m2", "c1", "y", 2)
	st.DeleteMessage(ctx, "m1")
	st.DeleteMessage(ctx, "m2")
	must(t, clearTombs(ctx, st, 1))
	got, _ := tombs(ctx, st)
	if len(got) != 1 || got[0].ID != "m2" {
		t.Fatalf("left %v", got)
	}
	must(t, Install(ctx, st)) // again: nothing breaks, nothing is lost
	if got, _ = tombs(ctx, st); len(got) != 1 {
		t.Fatal("install changed notes")
	}
}
