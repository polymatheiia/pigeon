package backup

import (
	"context"

	"unifiedmessenger/engine/store"
)

// Install makes the store note every message or chat it deletes. A backup
// removes content only for these notes: absence from the store is never a
// reason. It is safe to call on every start.
func Install(ctx context.Context, st *store.Store) error {
	return st.EnableTombstones(ctx)
}
