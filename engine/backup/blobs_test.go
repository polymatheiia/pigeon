package backup

import (
	"bytes"
	"context"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

type blobEnv struct {
	t      *testing.T
	dir    string // the backup folder
	src    string // what the phone holds
	tmp    string
	master []byte
}

const blobPass = "correct horse battery staple"

func newBlobEnv(t *testing.T) *blobEnv {
	t.Helper()
	e := &blobEnv{t: t, dir: t.TempDir(), src: t.TempDir(), tmp: t.TempDir()}
	master, err := setup(DirFolder{e.dir}, blobPass, e.tmp, fast)
	must(t, err)
	e.master = master
	return e
}

func (e *blobEnv) file(name, content string) Blob {
	e.t.Helper()
	p := filepath.Join(e.src, name)
	must(e.t, os.WriteFile(p, []byte(content), 0o600))
	return Blob{Name: name, Path: p}
}

func (e *blobEnv) set(owner, archive string, files ...Blob) BlobSet {
	return BlobSet{Owner: owner, Title: "Ann", Secret: []byte("database-key-of-" + owner),
		Archive: e.file("archive.zip", archive).Path, Files: files}
}

func (e *blobEnv) put(f Folder, scope string, set BlobSet) error {
	_, err := PutBlobs(ctx, f, e.master, scope, e.tmp, set)
	return err
}

type got struct {
	set     BlobSet
	missing int
	archive string
	files   map[string]string
}

func (e *blobEnv) get(scope string) (got, error) {
	e.t.Helper()
	dest := filepath.Join(e.t.TempDir(), "in")
	set, missing, err := GetBlobs(ctx, DirFolder{e.dir}, blobPass, scope, dest, e.tmp)
	if err != nil {
		if entries, _ := os.ReadDir(dest); len(entries) != 0 {
			e.t.Fatalf("a failed restore left %d entries", len(entries))
		}
		return got{}, err
	}
	out := got{set: set, missing: missing, files: map[string]string{}}
	read := func(p string) string {
		raw, err := os.ReadFile(p)
		must(e.t, err)
		return string(raw)
	}
	out.archive = read(set.Archive)
	for _, f := range set.Files {
		out.files[f.Name] = read(f.Path)
	}
	return out, nil
}

// nothing readable in the folder, and nothing left in the staging directory
func (e *blobEnv) sealedOnly(secrets ...string) {
	e.t.Helper()
	entries, err := os.ReadDir(e.dir)
	must(e.t, err)
	for _, entry := range entries {
		raw, err := os.ReadFile(filepath.Join(e.dir, entry.Name()))
		must(e.t, err)
		for _, s := range secrets {
			if bytes.Contains(raw, []byte(s)) || strings.Contains(entry.Name(), s) {
				e.t.Fatalf("%q is readable in the folder", s)
			}
		}
	}
	left, err := os.ReadDir(e.tmp)
	must(e.t, err)
	if len(left) != 0 {
		e.t.Fatalf("staging holds %d entries", len(left))
	}
}

func (e *blobEnv) count() int {
	entries, err := os.ReadDir(e.dir)
	must(e.t, err)
	return len(entries)
}

func TestBlobsComeBackAndNothingIsReadable(t *testing.T) {
	e := newBlobEnv(t)
	must(t, e.put(DirFolder{e.dir}, "simplex", e.set("p1", "ARCHIVE-ONE", e.file("photo.jpg", "PHOTO-BYTES"))))
	e.sealedOnly("ARCHIVE-ONE", "PHOTO-BYTES", "database-key-of-p1", "photo.jpg", "Ann", "p1")
	g, err := e.get("simplex")
	must(t, err)
	if g.archive != "ARCHIVE-ONE" || g.files["photo.jpg"] != "PHOTO-BYTES" || string(g.set.Secret) != "database-key-of-p1" ||
		g.set.Owner != "p1" || g.set.Title != "Ann" || g.missing != 0 {
		t.Fatalf("got %+v", g)
	}
	info, found, err := BlobsInfo(DirFolder{e.dir}, blobPass, "simplex", e.tmp)
	must(t, err)
	if !found || info.Owner != "p1" || info.Title != "Ann" || info.DoneMS == 0 {
		t.Fatalf("info %+v %v", info, found)
	}
	if _, found, err = BlobsInfo(DirFolder{e.dir}, blobPass, "simplex2", e.tmp); err != nil || found {
		t.Fatalf("another scope: %v %v", found, err)
	}
	if _, _, err = BlobsInfo(DirFolder{e.dir}, "not the passphrase", "simplex", e.tmp); !errors.Is(err, ErrWrongPassphrase) {
		t.Fatal(err)
	}
}

func TestBlobsThatAreGoneLeaveTheFolderAndMediaIsWrittenOnce(t *testing.T) {
	e := newBlobEnv(t)
	d := DirFolder{e.dir}
	kept, gone := e.file("kept", "KEPT"), e.file("gone", "GONE")
	must(t, e.put(d, "simplex", e.set("p1", "A1", kept, gone)))
	before := e.count()
	res, err := PutBlobs(ctx, d, e.master, "simplex", e.tmp, e.set("p1", "A2", kept))
	must(t, err)
	if e.count() != before-1 || res.Written != 1 { // the new archive only; the old one and "gone" left
		t.Fatalf("files %d then %d, written %d", before, e.count(), res.Written)
	}
	g, err := e.get("simplex")
	must(t, err)
	if g.archive != "A2" || len(g.files) != 1 {
		t.Fatalf("got %+v", g)
	}
}

func TestAnotherProfilesBackupIsNeverReplaced(t *testing.T) {
	e := newBlobEnv(t)
	d := DirFolder{e.dir}
	must(t, e.put(d, "simplex", e.set("p1", "A1")))
	before := e.count()
	if err := e.put(d, "simplex", e.set("p2", "B1")); !errors.Is(err, ErrBlobsOwner) {
		t.Fatal(err)
	}
	g, err := e.get("simplex")
	must(t, err)
	if e.count() != before || g.archive != "A1" {
		t.Fatal("the folder changed")
	}
	// Another scope is its own.
	must(t, e.put(d, "simplex2", e.set("p2", "B1")))
	g, err = e.get("simplex")
	must(t, err)
	if g.archive != "A1" {
		t.Fatal("scope simplex changed")
	}
}

// failAfter lets n puts through and fails the rest.
type failAfter struct {
	DirFolder
	n int
}

func (f *failAfter) Put(name, src string) error {
	if f.n == 0 {
		return errors.New("full")
	}
	f.n--
	return f.DirFolder.Put(name, src)
}

func TestAnInterruptedBlobRunKeepsTheLastBackupAndLeavesNoStrayPiece(t *testing.T) {
	for n := 0; n < 4; n++ {
		e := newBlobEnv(t)
		d := DirFolder{e.dir}
		must(t, e.put(d, "simplex", e.set("p1", "A1", e.file("one", "ONE"))))
		before := e.count()
		err := e.put(&failAfter{d, n}, "simplex", e.set("p1", "A2", e.file("two", "DISAPPEARS")))
		g, gerr := e.get("simplex")
		must(t, gerr)
		if err != nil && (g.archive != "A1" || g.files["one"] != "ONE") {
			t.Fatalf("after %d puts: got %+v", n, g)
		}
		// The next run, without what the cut run had begun to write, takes it out.
		must(t, e.put(d, "simplex", e.set("p1", "A3", e.file("one", "ONE"))))
		if e.count() != before {
			t.Fatalf("after %d puts: %d files, want %d", n, e.count(), before)
		}
	}
}

func TestACancelledBlobRunWritesNothingNew(t *testing.T) {
	e := newBlobEnv(t)
	done, cancel := context.WithCancel(ctx)
	cancel()
	_, err := PutBlobs(done, DirFolder{e.dir}, e.master, "simplex", e.tmp, e.set("p1", "A1"))
	if !errors.Is(err, context.Canceled) || e.count() != 1 {
		t.Fatal(err, e.count())
	}
}

func TestDamagedAndMissingBlobs(t *testing.T) {
	e := newBlobEnv(t)
	d := DirFolder{e.dir}
	must(t, e.put(d, "simplex", e.set("p1", "A1", e.file("one", "ONE"))))
	keys, err := KeysFromMaster(e.master)
	must(t, err)
	r := &runner{keys: keys, scope: "simplex"}
	piece := func(content string) string {
		return filepath.Join(e.dir, r.name(logicalBlob(digestOf([]byte(content)))))
	}

	// A file that is gone is counted and the rest comes back.
	must(t, os.Remove(piece("ONE")))
	g, err := e.get("simplex")
	must(t, err)
	if g.missing != 1 || len(g.files) != 0 || g.archive != "A1" {
		t.Fatalf("got %+v", g)
	}
	// A damaged archive leaves nothing behind.
	raw, err := os.ReadFile(piece("A1"))
	must(t, err)
	raw[len(raw)-1] ^= 1
	must(t, os.WriteFile(piece("A1"), raw, 0o600))
	if _, err = e.get("simplex"); !errors.Is(err, ErrDamaged) {
		t.Fatal(err)
	}
	// A damaged manifest is not written over: whose it is cannot be told.
	man := filepath.Join(e.dir, r.name(blobManifest))
	must(t, os.WriteFile(man, []byte("rubbish"), 0o600))
	if err = e.put(d, "simplex", e.set("p1", "A2")); !errors.Is(err, ErrDamaged) || !errors.Is(err, ErrBlobsDamaged) {
		t.Fatal(err)
	}
}

func TestAManifestCutEmptiedOrFlippedIsSaidToBeDamaged(t *testing.T) {
	harm := map[string]func([]byte) []byte{
		"empty":     func([]byte) []byte { return nil },
		"truncated": func(b []byte) []byte { return b[:len(b)/2] },
		"one byte":  func(b []byte) []byte { return b[:1] },
		"flipped":   func(b []byte) []byte { b[len(b)-1] ^= 1; return b },
	}
	for what, harmed := range harm {
		e := newBlobEnv(t)
		must(t, e.put(DirFolder{e.dir}, "simplex", e.set("p1", "A1")))
		e.damage("simplex", harmed)
		if err := e.put(DirFolder{e.dir}, "simplex", e.set("p1", "A2")); !errors.Is(err, ErrBlobsDamaged) {
			t.Errorf("%s: %v", what, err)
		}
	}
}

// damage changes the manifest of the scope.
func (e *blobEnv) damage(scope string, harmed func([]byte) []byte) {
	e.t.Helper()
	keys, err := KeysFromMaster(e.master)
	must(e.t, err)
	man := filepath.Join(e.dir, (&runner{keys: keys, scope: scope}).name(blobManifest))
	raw, err := os.ReadFile(man)
	must(e.t, err)
	must(e.t, os.WriteFile(man, harmed(raw), 0o600))
}

type failGet struct {
	DirFolder
	name string
}

func (f failGet) Get(name, dst string) error {
	if name == f.name {
		return errors.New("cannot read")
	}
	return f.DirFolder.Get(name, dst)
}

func TestTheScopeABackupGoesTo(t *testing.T) {
	all := []string{"a", "b", "c"}
	rubbish := func([]byte) []byte { return []byte("rubbish") }
	for _, c := range []struct {
		what    string
		held    map[string]string // scope to owner
		damaged []string
		want    string
	}{
		{"an empty folder", nil, nil, "a"},
		{"its own", map[string]string{"a": "me", "b": "me"}, nil, "a"},
		{"preferred is free, its own is elsewhere", map[string]string{"b": "me"}, nil, "a"},
		{"another's, the next is free", map[string]string{"a": "x"}, nil, "b"},
		{"another's, its own comes later", map[string]string{"a": "x", "c": "me"}, nil, "c"},
		{"damaged, the next is free", map[string]string{"a": "me"}, []string{"a"}, "b"},
		{"damaged, its own comes later", map[string]string{"a": "me", "c": "me"}, []string{"a"}, "c"},
		{"a damaged one is not taken for free", map[string]string{"a": "x", "b": "y"}, []string{"b"}, "c"},
		{"all taken", map[string]string{"a": "x", "b": "y", "c": "z"}, nil, "a"},
		{"all taken or damaged", map[string]string{"a": "x", "b": "y", "c": "z"}, []string{"a"}, "a"},
	} {
		e := newBlobEnv(t)
		d := DirFolder{e.dir}
		for scope, owner := range c.held {
			must(t, e.put(d, scope, e.set(owner, "A-"+scope)))
		}
		for _, scope := range c.damaged {
			e.damage(scope, rubbish)
		}
		got, err := PickScope(d, e.master, "me", "a", all, e.tmp)
		if err != nil || got != c.want {
			t.Errorf("%s: %q, %v; want %q", c.what, got, err, c.want)
		}
	}
}

func TestAScopeWithAnUploadThatWasCutIsTaken(t *testing.T) {
	e := newBlobEnv(t)
	d := DirFolder{e.dir}
	if err := e.put(&failAfter{d, 1}, "a", e.set("x", "A1")); err == nil {
		t.Fatal("the upload was not cut")
	}
	got, err := PickScope(d, e.master, "me", "a", []string{"a", "b"}, e.tmp)
	if err != nil || got != "b" {
		t.Fatal(got, err)
	}
}

func TestAScopeThatCannotBeReadIsNotTakenForFree(t *testing.T) {
	e := newBlobEnv(t)
	d := DirFolder{e.dir}
	must(t, e.put(d, "a", e.set("x", "A1")))
	must(t, e.put(d, "b", e.set("me", "B1")))
	keys, err := KeysFromMaster(e.master)
	must(t, err)
	for _, scope := range []string{"a", "b"} {
		f := failGet{d, (&runner{keys: keys, scope: scope}).name(blobManifest)}
		if got, err := PickScope(f, e.master, "me", "a", []string{"a", "b", "c"}, e.tmp); err == nil {
			t.Fatalf("%s cannot be read, picked %q", scope, got)
		}
	}
}

func TestBlobNamesThatLeaveTheDirectoryAreRefused(t *testing.T) {
	e := newBlobEnv(t)
	for _, name := range []string{"", ".", "..", "../x", "a/b"} {
		set := e.set("p1", "A1", Blob{Name: name, Path: e.file("f", "F").Path})
		if err := e.put(DirFolder{e.dir}, "simplex", set); err == nil {
			t.Fatalf("%q was taken", name)
		}
	}
}

func TestAMessageRestoreIgnoresTheBlobs(t *testing.T) {
	e := newEnv(t)
	e.chat("c1", "Ann")
	e.msg("m1", "c1", "hello", 1_000)
	e.run(nil)
	_, err := PutBlobs(ctx, e.folder, e.master, "simplex", e.tmp, BlobSet{Owner: "p", Secret: []byte("s"), Archive: newBlobEnv(t).file("a", "A").Path})
	must(t, err)
	res, err := Restore(ctx, newStore(t), e.folder, "correct horse", t.TempDir(), t.TempDir(), "", false)
	must(t, err)
	if res.Messages != 1 || len(res.Damaged) != 0 || len(res.Missing) != 0 {
		t.Fatalf("got %+v", res)
	}
}

func TestWhetherTorWasOnComesBackAndUnknownStaysUnknown(t *testing.T) {
	e := newBlobEnv(t)
	for _, want := range []string{"on", "off", ""} {
		set := e.set("p1", "A1")
		set.Tor = want
		must(t, e.put(DirFolder{e.dir}, "simplex", set))
		g, err := e.get("simplex")
		must(t, err)
		if g.set.Tor != want {
			t.Fatalf("tor %q came back as %q", want, g.set.Tor)
		}
	}
}

func TestAFileNameWithABackslashIsKept(t *testing.T) {
	e := newBlobEnv(t)
	must(t, e.put(DirFolder{e.dir}, "simplex", e.set("p1", "A1", e.file(`odd\name`, "ODD"))))
	g, err := e.get("simplex")
	must(t, err)
	if g.files[`odd\name`] != "ODD" || g.missing != 0 {
		t.Fatalf("got %+v", g)
	}
}
