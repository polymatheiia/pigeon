package backup

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

// The store owns its tables: this package asks it through its methods and never
// through the database handle. The handle's name is built here so that this file does not match itself.
func TestBackupDoesNotUseTheStoresDatabaseHandle(t *testing.T) {
	needle := "." + "DB" + "()"
	files, err := filepath.Glob("*.go")
	must(t, err)
	for _, f := range files {
		raw, err := os.ReadFile(f)
		must(t, err)
		for i, line := range strings.Split(string(raw), "\n") {
			if strings.Contains(line, needle) {
				t.Errorf("%s:%d reaches into the store's tables", f, i+1)
			}
		}
	}
}
