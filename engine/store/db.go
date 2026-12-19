package store

import (
	"encoding/hex"
	"fmt"
	"net/url"

	// Do not add mattn/go-sqlite3 or dbutil/litestream anywhere in this module:
	// mattn registers the same "sqlite3" driver name and the program panics at start.
	"github.com/ncruces/go-sqlite3"
	_ "github.com/ncruces/go-sqlite3/driver"
	"github.com/ncruces/go-sqlite3/ext/fts5"
	_ "github.com/ncruces/go-sqlite3/vfs/adiantum"
	"go.mau.fi/util/dbutil"
)

func init() {
	// The search index (migration 17) is an FTS5 table: every connection must have the module.
	sqlite3.AutoExtension(fts5.Register)
}

const keyLength = 32

// OpenDB opens the encrypted database at path, creating it if needed.
// The URI built here contains the key: never log it or put it in an error.
func OpenDB(path string, key []byte) (*dbutil.Database, error) {
	if len(key) != keyLength {
		return nil, fmt.Errorf("database key must be %d bytes, got %d", keyLength, len(key))
	}
	uri := url.URL{
		Scheme:   "file",
		OmitHost: true,
		Path:     path,
		RawQuery: "vfs=adiantum&hexkey=" + hex.EncodeToString(key) +
			"&_txlock=immediate" +
			"&_pragma=busy_timeout(10000)" +
			"&_pragma=journal_mode(wal)" +
			"&_pragma=foreign_keys(on)" +
			"&_pragma=temp_store(memory)" +
			// An unsent message's text must not stay in a free page.
			"&_pragma=secure_delete(on)",
	}
	db, err := dbutil.NewWithDialect(uri.String(), "sqlite3")
	if err != nil {
		return nil, fmt.Errorf("open database: %w", err)
	}
	return db, nil
}
