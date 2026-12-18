package backup

import (
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strings"
)

// Folder is where the pieces live. The app implements it on the folder the
// owner picked; the files cross it as local paths so that a large file is never
// held whole. Put is complete or leaves nothing under the name.
type Folder interface {
	// List returns the names of the files, one per line.
	List() (string, error)
	// Get copies the named file to the local path dst.
	Get(name, dst string) error
	// Put copies the local file src to the name, replacing what is there.
	Put(name, src string) error
	// Delete removes the file. A missing file is not an error.
	Delete(name string) error
}

const tempSuffix = ".part"

// DirFolder is a Folder on a directory.
type DirFolder struct{ Dir string }

func (d DirFolder) List() (string, error) {
	entries, err := os.ReadDir(d.Dir)
	if err != nil {
		return "", err
	}
	var names []string
	for _, e := range entries {
		if !e.IsDir() && !strings.HasSuffix(e.Name(), tempSuffix) {
			names = append(names, e.Name())
		}
	}
	return strings.Join(names, "\n"), nil
}

func (d DirFolder) path(name string) (string, error) {
	if name == "" || name != filepath.Base(name) || strings.HasSuffix(name, tempSuffix) {
		return "", fmt.Errorf("bad file name")
	}
	return filepath.Join(d.Dir, name), nil
}

func (d DirFolder) Get(name, dst string) error {
	p, err := d.path(name)
	if err != nil {
		return err
	}
	return copyFile(dst, p)
}

func (d DirFolder) Put(name, src string) error {
	p, err := d.path(name)
	if err != nil {
		return err
	}
	tmp := p + tempSuffix
	if err = copyFile(tmp, src); err != nil {
		os.Remove(tmp)
		return err
	}
	if err = os.Rename(tmp, p); err != nil {
		os.Remove(tmp)
		return err
	}
	return nil
}

func (d DirFolder) Delete(name string) error {
	p, err := d.path(name)
	if err != nil {
		return err
	}
	if err = os.Remove(p); err != nil && !os.IsNotExist(err) {
		return err
	}
	return nil
}

func copyFile(dst, src string) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.OpenFile(dst, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o600)
	if err != nil {
		return err
	}
	if _, err = io.Copy(out, in); err != nil {
		out.Close()
		return err
	}
	if err = out.Sync(); err != nil {
		out.Close()
		return err
	}
	return out.Close()
}

func listNames(f Folder) (map[string]bool, error) {
	raw, err := f.List()
	if err != nil {
		return nil, err
	}
	names := map[string]bool{}
	for _, n := range strings.Split(raw, "\n") {
		if n != "" {
			names[n] = true
		}
	}
	return names, nil
}
