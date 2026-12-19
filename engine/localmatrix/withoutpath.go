package localmatrix

import (
	"errors"
	"io/fs"
)

// withoutPath is err without the path of the file it names, which is the
// app's private storage. An error that names no path stays as it is.
func withoutPath(err error) error {
	var pathErr *fs.PathError
	if errors.As(err, &pathErr) {
		return pathErr.Err
	}
	return err
}
