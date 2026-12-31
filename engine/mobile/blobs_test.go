package mobile

import (
	"os"
	"path/filepath"
	"strconv"
	"testing"

	"github.com/stretchr/testify/require"

	"pigeon/engine/backup"
)

func TestBlobsThroughTheBinding(t *testing.T) {
	s, _, _, _ := loggedInWithChat(t)
	f := folder{backup.DirFolder{Dir: t.TempDir()}}
	key, err := s.BackupSetup(f, "a long passphrase")
	require.NoError(t, err)
	src, tmp := filepath.Join(t.TempDir(), "a.zip"), t.TempDir()
	require.NoError(t, os.WriteFile(src, []byte("ARCHIVE"), 0o600))
	spec := func(owner string) string {
		return `{"owner":"` + owner + `","title":"Ann","tor":"on","archive":` + strconv.Quote(src) + `,"files":[]}`
	}
	require.NoError(t, BackupBlobs(f, key, "simplex", tmp, spec("p1"), []byte("dbkey")))
	require.ErrorContains(t, BackupBlobs(f, key, "simplex", tmp, spec("p2"), []byte("x")), BackupOtherProfile)

	info, err := BlobsInfo(f, "a long passphrase", "simplex", tmp)
	require.NoError(t, err)
	require.Contains(t, info, `"owner":"p1"`)
	info, err = BlobsInfo(f, "a long passphrase", "simplex2", tmp)
	require.NoError(t, err)
	require.Empty(t, info)
	_, err = BlobsInfo(f, "wrong", "simplex", tmp)
	require.ErrorContains(t, err, BackupWrongPassphrase)

	// The key a run uses also says what the scope holds.
	info, err = BlobsInfoWithKey(f, key, "simplex", tmp)
	require.NoError(t, err)
	require.Contains(t, info, `"owner":"p1"`)
	_, err = BlobsInfoWithKey(f, make([]byte, 32), "simplex", tmp)
	require.ErrorContains(t, err, BackupWrongPassphrase)

	dest := t.TempDir()
	got, err := RestoreBlobs(f, "a long passphrase", "simplex", dest, tmp)
	require.NoError(t, err)
	require.Equal(t, "p1", got.Owner)
	require.Equal(t, "on", got.Tor)
	require.Equal(t, []byte("dbkey"), got.Secret())
	raw, err := os.ReadFile(filepath.Join(dest, "archive.zip"))
	require.NoError(t, err)
	require.Equal(t, "ARCHIVE", string(raw))
}

// The app tells a damaged manifest from other damage, and picks another scope for it, by these.
func TestTheDamagedMessageAndTheScopePickedThroughTheBinding(t *testing.T) {
	require.Equal(t, BackupDamaged, backup.ErrBlobsDamaged.Error())
	s, _, _, _ := loggedInWithChat(t)
	f := folder{backup.DirFolder{Dir: t.TempDir()}}
	key, err := s.BackupSetup(f, "a long passphrase")
	require.NoError(t, err)
	tmp := t.TempDir()
	archive := filepath.Join(t.TempDir(), "a.zip")
	require.NoError(t, os.WriteFile(archive, []byte("A"), 0o600))
	require.NoError(t, BackupBlobs(f, key, "simplex", tmp, `{"owner":"p1","archive":"`+archive+`"}`, []byte("x")))
	scope, err := PickBlobScope(f, key, "p2", "simplex", `["simplex","simplex2"]`, tmp)
	require.NoError(t, err)
	require.Equal(t, "simplex2", scope)
	_, err = PickBlobScope(f, key, "p2", "simplex", `simplex2`, tmp)
	require.Error(t, err)
}
