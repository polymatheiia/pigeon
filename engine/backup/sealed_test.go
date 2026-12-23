package backup

import (
	"os"
	"path/filepath"
	"testing"

	"pigeon/engine/sealed"
)

// A file that is sealed on the phone goes into the backup as its content: another phone has another key.
func TestASealedFileIsBackedUpAsItsContent(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "Anna")
	plain := e.file("m1", "c1", "PHOTO-CONTENT", dec2026)
	path, err := e.st.Files().Seal(plain)
	must(t, err)
	must(t, os.Remove(plain))
	must(t, e.st.MoveFile(ctx, plain, path))
	e.run(nil)

	g := newTarget(t)
	other, err := sealed.New(append([]byte{9}, testKey()[1:]...))
	must(t, err)
	g.st.SetFiles(other)
	res, err := g.restore(t, e, "correct horse", false)
	must(t, err)
	if res.Files != 1 {
		t.Fatalf("%+v", res)
	}
	m, _, err := g.st.Message(ctx, "m1")
	must(t, err)
	got, err := g.st.Files().ReadFile(m.Media.Path)
	if err != nil || string(got) != "PHOTO-CONTENT" || filepath.Dir(m.Media.Path) != g.media {
		t.Fatalf("%q %v", got, err)
	}
}
