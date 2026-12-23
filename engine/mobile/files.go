package mobile

import (
	"errors"
	"io"

	"pigeon/engine/sealed"
)

// SealedSuffix ends the name of every sealed file.
const SealedSuffix = sealed.Suffix

// maxRead is the most one ReadAt returns, whatever is asked for.
const maxRead = 1 << 20

// Files opens and writes the files the app and its engines keep encrypted.
type Files struct{ box *sealed.Box }

// NewFiles returns the files of a 32 byte key, the one the engines are opened with.
func NewFiles(key []byte) (*Files, error) {
	box, err := sealed.New(key)
	if err != nil {
		return nil, err
	}
	return &Files{box}, nil
}

// Open opens a file's content for reading. A name that does not end in
// SealedSuffix is a plain file and is read as it is.
func (f *Files) Open(path string) (*FileReader, error) {
	r, err := f.box.Open(path)
	if err != nil {
		return nil, err
	}
	return &FileReader{r}, nil
}

// Create starts a sealed file at path, which ends in SealedSuffix.
func (f *Files) Create(path string) (*FileWriter, error) {
	w, err := f.box.Create(path)
	if err != nil {
		return nil, err
	}
	return &FileWriter{w}, nil
}

// FileReader is an open file. ReadAt may be called from several threads.
type FileReader struct{ r *sealed.Reader }

// Size is the size of the content.
func (r *FileReader) Size() int64 { return r.r.Size() }

// ReadAt returns up to count bytes from offset on: fewer where the content ends or
// where count is over 1 MiB, and none at the end.
func (r *FileReader) ReadAt(offset, count int64) ([]byte, error) {
	if offset < 0 || count < 0 {
		return nil, errors.New("not a place in the file")
	}
	left := max(r.r.Size()-offset, 0)
	data := make([]byte, min(count, left, maxRead))
	n, err := r.r.ReadAt(data, offset)
	if err != nil && !errors.Is(err, io.EOF) {
		return nil, err
	}
	return data[:n], nil
}

func (r *FileReader) Close() error { return r.r.Close() }

// FileWriter is a sealed file that is being written, by one thread. Commit puts it
// under its name; Close without that leaves nothing.
type FileWriter struct{ w *sealed.Writer }

func (w *FileWriter) Write(data []byte) error {
	_, err := w.w.Write(data)
	return err
}

func (w *FileWriter) Commit() error { return w.w.Commit() }

func (w *FileWriter) Close() error { return w.w.Close() }
