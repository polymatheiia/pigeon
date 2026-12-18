// Package storetest holds what tests outside the store need to look at or
// break in a store's tables, so that they do not reach into the database.
// Do not import it from code that ships.
package storetest

import (
	"testing"

	"unifiedmessenger/engine/store"
)

// Exec runs a statement on the store's database.
func Exec(t *testing.T, st *store.Store, query string, args ...any) {
	t.Helper()
	if _, err := st.DB().Exec(t.Context(), query, args...); err != nil {
		t.Fatal(err)
	}
}

// Int runs a query that returns one number.
func Int(t *testing.T, st *store.Store, query string, args ...any) (n int64) {
	t.Helper()
	if err := st.DB().QueryRow(t.Context(), query, args...).Scan(&n); err != nil {
		t.Fatal(err)
	}
	return n
}

// Count is the number of rows of "table [WHERE ...]".
func Count(t *testing.T, st *store.Store, from string) int {
	t.Helper()
	return int(Int(t, st, "SELECT COUNT(*) FROM "+from))
}

// String runs a query that returns one text.
func String(t *testing.T, st *store.Store, query string, args ...any) (s string) {
	t.Helper()
	if err := st.DB().QueryRow(t.Context(), query, args...).Scan(&s); err != nil {
		t.Fatal(err)
	}
	return s
}

// FailInserts makes every insert into the table fail, as a full disk would,
// until AllowInserts.
func FailInserts(t *testing.T, st *store.Store, table string) {
	t.Helper()
	Exec(t, st, "CREATE TRIGGER IF NOT EXISTS test_fail_"+table+" BEFORE INSERT ON "+table+" BEGIN SELECT RAISE(ABORT, 'no'); END")
}

func AllowInserts(t *testing.T, st *store.Store, table string) {
	t.Helper()
	Exec(t, st, "DROP TRIGGER IF EXISTS test_fail_"+table)
}
