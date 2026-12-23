package backup

import (
	"context"
	"path/filepath"
	"testing"

	"pigeon/engine/sealed"
	"pigeon/engine/store"
)

var ctx = context.Background()

func testKey() []byte {
	k := make([]byte, 32)
	for i := range k {
		k[i] = byte(i + 1)
	}
	return k
}

func newStore(t *testing.T) *store.Store {
	t.Helper()
	db, err := store.OpenDB(filepath.Join(t.TempDir(), "um.db"), testKey())
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.RawDB.Close() })
	st, err := store.Open(ctx, db)
	if err != nil {
		t.Fatal(err)
	}
	box, err := sealed.New(testKey())
	if err != nil {
		t.Fatal(err)
	}
	st.SetFiles(box)
	if err = st.EnableTombstones(ctx); err != nil {
		t.Fatal(err)
	}
	return st
}

func must(t *testing.T, err error) {
	t.Helper()
	if err != nil {
		t.Fatal(err)
	}
}

func addMsg(t *testing.T, st *store.Store, id, chat, body string, ts int64) {
	t.Helper()
	_, err := st.UpsertMessage(ctx, store.Message{ID: id, ChatID: chat, Body: body, Status: "sent", TimestampMS: ts})
	must(t, err)
}
