package mobile

import (
	"context"
	"encoding/json"
	"errors"
	"sync"

	"pigeon/engine/backup"
)

// The blob calls need no session: what they back up (a SimpleX profile) has no engine of its own.

// BackupOtherProfile starts the message of the error for a scope that holds another profile's backup.
const BackupOtherProfile = "the folder holds the backup of another profile"

// BackupDamaged starts the message of the error for a scope whose manifest does not open or parse.
const BackupDamaged = "damaged piece: a profile's backup manifest"

var (
	blobsMu     sync.Mutex // one blob call at a time
	blobsStopMu sync.Mutex
	blobsStop   context.CancelFunc
)

func blobsContext() (context.Context, func()) {
	blobsMu.Lock()
	ctx, cancel := context.WithCancel(context.Background())
	blobsStopMu.Lock()
	blobsStop = cancel
	blobsStopMu.Unlock()
	return ctx, func() {
		blobsStopMu.Lock()
		blobsStop = nil
		blobsStopMu.Unlock()
		cancel()
		blobsMu.Unlock()
	}
}

// CancelBlobs stops the blob call that is running, between two files.
func CancelBlobs() {
	blobsStopMu.Lock()
	defer blobsStopMu.Unlock()
	if blobsStop != nil {
		blobsStop()
	}
}

type blobsSpec struct {
	Owner        string        `json:"owner"`
	Title        string        `json:"title"`
	Disappearing bool          `json:"disappearing"`
	Tor          string        `json:"tor"`
	Archive      string        `json:"archive"`
	Files        []backup.Blob `json:"files"`
}

// BackupBlobs makes what setJSON names, with secret, what the scope holds. setJSON is an object with owner, title,
// disappearing, tor ("on", "off" or ""), archive (a path) and files (each a name and a path). secret is only ever written sealed.
func BackupBlobs(folder BackupFolder, key []byte, scope, tmpDir, setJSON string, secret []byte) error {
	var spec blobsSpec
	if err := json.Unmarshal([]byte(setJSON), &spec); err != nil {
		return errors.New("the blob set is not a JSON object")
	}
	ctx, done := blobsContext()
	defer done()
	_, err := backup.PutBlobs(ctx, folder, key, scope, tmpDir, backup.BlobSet{
		Owner: spec.Owner, Title: spec.Title, Disappearing: spec.Disappearing, Archive: spec.Archive, Files: spec.Files,
		Secret: secret, Tor: spec.Tor,
	})
	return err
}

// PickBlobScope is the scope that owner's backup is to go to, given the one it went to before (or would by its
// account) and, as a JSON list, every scope a backup can be in. See [backup.PickScope].
func PickBlobScope(folder BackupFolder, key []byte, owner, preferred, scopesJSON, tmpDir string) (string, error) {
	var all []string
	if err := json.Unmarshal([]byte(scopesJSON), &all); err != nil {
		return "", errors.New("the scopes are not a JSON list")
	}
	_, done := blobsContext()
	defer done()
	return backup.PickScope(folder, key, owner, preferred, all, tmpDir)
}

// BlobsInfo returns, as JSON, whose backup the scope holds, or "" for none.
func BlobsInfo(folder BackupFolder, passphrase, scope, tmpDir string) (string, error) {
	_, done := blobsContext()
	defer done()
	info, found, err := backup.BlobsInfo(folder, passphrase, scope, tmpDir)
	if err != nil || !found {
		return "", err
	}
	return toJSON(info, nil)
}

// BlobsInfoWithKey is BlobsInfo with the backup's key in place of the passphrase.
func BlobsInfoWithKey(folder BackupFolder, key []byte, scope, tmpDir string) (string, error) {
	_, done := blobsContext()
	defer done()
	info, found, err := backup.BlobsInfoWithKey(folder, key, scope, tmpDir)
	if err != nil || !found {
		return "", err
	}
	return toJSON(info, nil)
}

// RestoredBlobs is what RestoreBlobs brought, besides the files.
type RestoredBlobs struct {
	Owner   string
	Title   string
	Missing int    // files that were gone or damaged
	Tor     string // as it was backed up: "on", "off" or "" for not said
	secret  []byte
}

// Secret is what was sealed with the set.
func (r *RestoredBlobs) Secret() []byte { return r.secret }

// RestoreBlobs writes the scope's set into destDir: the archive as destDir/archive.zip, the files under
// destDir/files.
func RestoreBlobs(folder BackupFolder, passphrase, scope, destDir, tmpDir string) (*RestoredBlobs, error) {
	ctx, done := blobsContext()
	defer done()
	set, missing, err := backup.GetBlobs(ctx, folder, passphrase, scope, destDir, tmpDir)
	if err != nil {
		return nil, err
	}
	return &RestoredBlobs{Owner: set.Owner, Title: set.Title, Tor: set.Tor, Missing: missing, secret: set.Secret}, nil
}
