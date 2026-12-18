package backup

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func writeLocal(t *testing.T, content string) string {
	t.Helper()
	p := filepath.Join(t.TempDir(), "src")
	if err := os.WriteFile(p, []byte(content), 0o600); err != nil {
		t.Fatal(err)
	}
	return p
}

func TestDirFolderPutGetDelete(t *testing.T) {
	f := DirFolder{Dir: t.TempDir()}
	if err := f.Put("a.um", writeLocal(t, "one")); err != nil {
		t.Fatal(err)
	}
	if err := f.Put("a.um", writeLocal(t, "two")); err != nil {
		t.Fatal(err)
	}
	dst := filepath.Join(t.TempDir(), "dst")
	if err := f.Get("a.um", dst); err != nil {
		t.Fatal(err)
	}
	if got, _ := os.ReadFile(dst); string(got) != "two" {
		t.Fatalf("got %q", got)
	}
	if err := f.Delete("a.um"); err != nil || f.Delete("a.um") != nil {
		t.Fatal("delete")
	}
	if names, _ := f.List(); names != "" {
		t.Fatalf("list %q", names)
	}
}

func TestDirFolderFailedPutLeavesOldFile(t *testing.T) {
	f := DirFolder{Dir: t.TempDir()}
	if err := f.Put("a.um", writeLocal(t, "old")); err != nil {
		t.Fatal(err)
	}
	if err := f.Put("a.um", filepath.Join(t.TempDir(), "missing")); err == nil {
		t.Fatal("expected an error")
	}
	got, _ := os.ReadFile(filepath.Join(f.Dir, "a.um"))
	if string(got) != "old" {
		t.Fatalf("got %q", got)
	}
}

func TestDirFolderListHidesTempFilesAndRejectsPaths(t *testing.T) {
	f := DirFolder{Dir: t.TempDir()}
	os.WriteFile(filepath.Join(f.Dir, "b.um.part"), []byte("x"), 0o600)
	os.WriteFile(filepath.Join(f.Dir, "c.um"), []byte("x"), 0o600)
	names, _ := f.List()
	if strings.Contains(names, "part") || names != "c.um" {
		t.Fatalf("list %q", names)
	}
	for _, bad := range []string{"../x", "a/b", "", "x.part"} {
		if f.Put(bad, writeLocal(t, "x")) == nil {
			t.Errorf("accepted %q", bad)
		}
	}
}
