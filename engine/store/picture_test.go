package store

import (
	"testing"

	"github.com/stretchr/testify/require"
)

func TestPictureRoundTripAndNone(t *testing.T) {
	s := open(t)
	_, found, err := s.Picture(ctx, "c1")
	require.NoError(t, err)
	require.False(t, found)

	require.NoError(t, s.SetPicture(ctx, "c1", "/cache/c1", 100, 5))
	p, found, err := s.Picture(ctx, "c1")
	require.NoError(t, err)
	require.True(t, found)
	require.Equal(t, Picture{Path: "/cache/c1", FetchedMS: 5}, p)

	require.NoError(t, s.SetPicture(ctx, "c2", "", 0, 7))
	p, found, err = s.Picture(ctx, "c2")
	require.NoError(t, err)
	require.True(t, found, "no picture is remembered too")
	require.Empty(t, p.Path)
}

func TestPicturesAreEvictedWithTheMessageFilesOldestFirst(t *testing.T) {
	s := open(t)
	cached(t, s, "c1", "m1", "", "/cache/m1", 10)
	require.NoError(t, s.SetPicture(ctx, "c1", "/cache/p1", 400, 5))
	require.NoError(t, s.SetPicture(ctx, "c2", "/cache/p2", 400, 20))
	require.NoError(t, s.SetPicture(ctx, "c3", "", 0, 1))

	paths, err := s.EvictMedia(ctx, 800)
	require.NoError(t, err)
	require.Equal(t, []string{"/cache/p1"}, paths, "the oldest used file goes first, picture or not")
	_, found, _ := s.Picture(ctx, "c1")
	require.False(t, found, "an evicted picture is fetched again when shown")
	_, found, _ = s.Picture(ctx, "c3")
	require.True(t, found, "a row without a file takes no room")

	require.NoError(t, s.TouchPicture(ctx, "c2", 30))
	paths, err = s.EvictMedia(ctx, 400)
	require.NoError(t, err)
	require.Equal(t, []string{"/cache/m1"}, paths, "a picture just shown outlasts older files")
}

func TestDeletingAChatReturnsItsPictureFile(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1"}))
	require.NoError(t, s.SetPicture(ctx, "c1", "/cache/p1", 400, 5))
	paths, err := s.DeleteChat(ctx, "c1")
	require.NoError(t, err)
	require.Equal(t, []string{"/cache/p1"}, paths)
	_, found, _ := s.Picture(ctx, "c1")
	require.False(t, found)
}
