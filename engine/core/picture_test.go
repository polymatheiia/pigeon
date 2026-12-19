package core

import (
	"errors"
	"fmt"
	"os"
	"testing"
	"time"

	"github.com/stretchr/testify/require"

	"unifiedmessenger/engine/fakenet"
	"unifiedmessenger/engine/store"
)

func chatWithPicture(t *testing.T, data []byte) (*Engine, *fakenet.Network, store.Chat) {
	t.Helper()
	e, net, _ := loggedIn(t)
	net.SetAvatar("anna-id", data)
	net.AddChat("anna", fakenet.ChatSpec{Direct: true, Peer: "anna-id"})
	net.Deliver("anna", "m1", "anna-id", "hi")
	return e, net, onlyChat(t, e)
}

func TestPictureIsFetchedOnlyWhenAskedForAndOnlyOnce(t *testing.T) {
	e, net, chat := chatWithPicture(t, []byte("png-bytes"))
	// The bridge may read a ghost's info when the chat appears: that is not ours.
	before := net.AvatarFetches()
	_, err := e.Chats(ctx)
	require.NoError(t, err)
	_, err = e.Registry().Rows(ctx)
	require.NoError(t, err)
	require.Equal(t, before, net.AvatarFetches(), "listing chats fetches no picture")

	path, err := e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.NotEmpty(t, path)
	got, err := os.ReadFile(path)
	require.NoError(t, err)
	require.Equal(t, "png-bytes", string(got))
	require.Equal(t, before+1, net.AvatarFetches())

	again, err := e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.Equal(t, path, again)
	require.Equal(t, before+1, net.AvatarFetches(), "the second ask is served from the cache")
}

func TestPictureAskedForTwiceAtOnceIsFetchedOnce(t *testing.T) {
	e, net, chat := chatWithPicture(t, []byte("x"))
	before := net.AvatarFetches()
	done := make(chan string, 2)
	for range 2 {
		go func() {
			path, err := e.ProfilePicture(ctx, chat.ID)
			if err != nil {
				path = err.Error()
			}
			done <- path
		}()
	}
	a, b := <-done, <-done
	require.Equal(t, a, b)
	require.Equal(t, before+1, net.AvatarFetches())
}

func TestChatWithoutAPictureOrAGroupShowsNoneAndAGroupAsksNothing(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.AddChat("bob", fakenet.ChatSpec{Direct: true, Peer: "bob-id"})
	net.Deliver("bob", "m1", "bob-id", "hi")
	net.AddChat("team", fakenet.ChatSpec{})
	net.Deliver("team", "m2", "bob-id", "hi")
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	for _, c := range chats {
		path, err := e.ProfilePicture(ctx, c.ID)
		require.NoError(t, err, c.Name)
		require.Empty(t, path, c.Name)
	}
	require.Zero(t, net.AvatarFetches())
	for _, c := range chats {
		_, found, err := e.st.Picture(ctx, c.ID)
		require.NoError(t, err)
		// By now bob has a name, so the network answers nothing about him: that is not remembered as "none".
		require.False(t, found, c.Name)
	}
}

func TestPictureThatFailsIsNotAskedAgainRightAway(t *testing.T) {
	e, net, chat := chatWithPicture(t, []byte("x"))
	before := net.AvatarFetches()
	net.FailAvatars(errors.New("offline"))
	_, err := e.ProfilePicture(ctx, chat.ID)
	require.ErrorIs(t, err, ErrPictureFailed)
	require.Equal(t, before+1, net.AvatarFetches())
	net.FailAvatars(nil)
	_, err = e.ProfilePicture(ctx, chat.ID)
	require.ErrorIs(t, err, ErrPictureFailed)
	require.Equal(t, before+1, net.AvatarFetches(), "no second request inside the wait")

	e.pictures.mu.Lock()
	e.pictures.failed[chat.ID] = time.Now().Add(-time.Hour)
	e.pictures.mu.Unlock()
	path, err := e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.NotEmpty(t, path)
}

func TestPictureIsFetchedAgainAfterAWeekOrWhenItsFileIsGone(t *testing.T) {
	e, net, chat := chatWithPicture(t, []byte("x"))
	path, err := e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	before := net.AvatarFetches()

	require.NoError(t, os.Remove(path))
	_, err = e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.Equal(t, before+1, net.AvatarFetches())

	require.NoError(t, e.st.SetPicture(ctx, chat.ID, path, 1, time.Now().Add(-8*24*time.Hour).UnixMilli()))
	_, err = e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.Equal(t, before+2, net.AvatarFetches())
}

func TestPictureLeavesWhenTheMediaCacheFillsUp(t *testing.T) {
	e, net, chat := chatWithPicture(t, []byte("0123456789"))
	e.mediaLimit = 5
	path, err := e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.Empty(t, path, "no room for it")
	_, err = os.Stat(e.cfg.DataDir + "/media/pictures")
	require.NoError(t, err)

	e.mediaLimit = 1 << 20
	before := net.AvatarFetches()
	path, err = e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.NotEmpty(t, path)
	require.Equal(t, before+1, net.AvatarFetches(), "an evicted picture is fetched again when shown")

	// Another picture takes the room: the one shown longer ago goes.
	net.SetAvatar("bob-id", []byte("abcdefghij"))
	net.AddChat("bob", fakenet.ChatSpec{Direct: true, Peer: "bob-id"})
	net.Deliver("bob", "m2", "bob-id", "hi")
	var bob store.Chat
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	for _, c := range chats {
		if c.Name == "bob" {
			bob = c
		}
	}
	e.mediaLimit = 10
	bobPath, err := e.ProfilePicture(ctx, bob.ID)
	require.NoError(t, err)
	require.NotEmpty(t, bobPath)
	_, err = os.Stat(path)
	require.ErrorIs(t, err, os.ErrNotExist, "evicted with the other cached files")
}

func TestDeletingAChatRemovesItsPictureFile(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.SetAvatar("eve-id", []byte("x"))
	net.AddChat("r1", fakenet.ChatSpec{Direct: true, Request: true, Peer: "eve-id"})
	net.Deliver("r1", "m1", "eve-id", "hi")
	chat := onlyChat(t, e)
	path, err := e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.NotEmpty(t, path)
	require.NoError(t, e.DeleteRequest(ctx, chat.ID))
	_, err = os.Stat(path)
	require.ErrorIs(t, err, os.ErrNotExist)
}

func TestMissingPictureIsRememberedForAWeek(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.AddChat("bob", fakenet.ChatSpec{Direct: true, Peer: "bob-id"})
	net.Deliver("bob", "m1", "bob-id", "hi")
	chat := onlyChat(t, e)
	hourAgo := time.Now().Add(-time.Hour).UnixMilli()
	require.NoError(t, e.st.SetPicture(ctx, chat.ID, "", 0, hourAgo))
	path, err := e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.Empty(t, path)
	pic, _, err := e.st.Picture(ctx, chat.ID)
	require.NoError(t, err)
	require.Equal(t, hourAgo, pic.FetchedMS, "not asked again")
}

func TestShowingAPictureCountsAsUsingIt(t *testing.T) {
	e, _, chat := chatWithPicture(t, []byte("x"))
	_, err := e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	_, err = e.db.Exec(ctx, "UPDATE um_picture SET used_ms = 1")
	require.NoError(t, err)
	_, err = e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	var used int64
	require.NoError(t, e.db.QueryRow(ctx, "SELECT used_ms FROM um_picture").Scan(&used))
	require.Greater(t, used, int64(1))
}

func TestAHugePictureIsNotKept(t *testing.T) {
	e, _, chat := chatWithPicture(t, make([]byte, maxPictureBytes+1))
	path, err := e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.Empty(t, path)
}

// What the network gave while the person was first met is kept, so a person the network now answers nothing about
// (it already has their name) still shows it.
func TestAPictureGivenWhenThePersonWasMetShowsWhenTheNetworkNowSaysNothing(t *testing.T) {
	e, net, chat := chatWithPicture(t, []byte("png-bytes"))
	net.SilenceUserInfo("anna-id", true)
	fetches := net.AvatarFetches()
	path, err := e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.NotEmpty(t, path)
	data, err := os.ReadFile(path)
	require.NoError(t, err)
	require.Equal(t, []byte("png-bytes"), data)
	require.Equal(t, fetches, net.AvatarFetches(), "read from what was kept: the network was not asked for the file again")
	_, err = e.db.Exec(ctx, "UPDATE um_picture SET fetched_ms = 1") // a week later the stored one still serves
	require.NoError(t, err)
	path, err = e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.NotEmpty(t, path)
}

func TestAnswerOfNothingAboutAPersonIsNotRememberedAsNoPicture(t *testing.T) {
	e, net, _ := loggedIn(t)
	net.AddChat("anna", fakenet.ChatSpec{Direct: true, Peer: "anna-id"})
	net.Deliver("anna", "m1", "anna-id", "hi")
	chat := onlyChat(t, e)
	net.SetAvatar("anna-id", []byte("png-bytes")) // given after the person was met: nothing was kept
	net.SilenceUserInfo("anna-id", true)
	path, err := e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.Empty(t, path)
	_, found, err := e.st.Picture(ctx, chat.ID)
	require.NoError(t, err)
	require.False(t, found, "the network said nothing: that is not 'no picture' for a week")

	// Once the network answers, and the short wait is over, the picture comes.
	net.SilenceUserInfo("anna-id", false)
	e.pictures.mu.Lock()
	e.pictures.failed[chat.ID] = time.Now().Add(-time.Hour)
	e.pictures.mu.Unlock()
	path, err = e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.NotEmpty(t, path)
}

func TestPictureFollowsTheEnginesClock(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	net.SetAvatar("anna-id", []byte("x"))
	net.AddChat("anna", fakenet.ChatSpec{Direct: true, Peer: "anna-id"})
	net.Deliver("anna", "m1", "anna-id", "hi")
	chat := onlyChat(t, e)
	net.FailAvatars(errors.New("offline"))
	_, err := e.ProfilePicture(ctx, chat.ID)
	require.ErrorIs(t, err, ErrPictureFailed)
	net.FailAvatars(nil)
	c.Advance(11 * time.Minute)
	path, err := e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.NotEmpty(t, path, "the wait after a failure is over by the engine's clock")

	before := net.AvatarFetches()
	c.Advance(6 * 24 * time.Hour)
	_, err = e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.Equal(t, before, net.AvatarFetches(), "still fresh after six days")
	c.Advance(2 * 24 * time.Hour)
	_, err = e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.Equal(t, before+1, net.AvatarFetches(), "asked again after a week")
}

func TestPictureBookkeepingDoesNotGrowWithEveryChatEverAskedAbout(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	net.SetAvatar("anna-id", []byte("x"))
	net.SetAvatar("bob-id", []byte("x"))
	net.AddChat("anna", fakenet.ChatSpec{Direct: true, Peer: "anna-id"})
	net.AddChat("bob", fakenet.ChatSpec{Direct: true, Peer: "bob-id"})
	net.Deliver("anna", "m1", "anna-id", "hi")
	net.Deliver("bob", "m2", "bob-id", "hi")
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	require.Len(t, chats, 2)
	net.FailAvatars(errors.New("offline"))
	_, err = e.ProfilePicture(ctx, chats[0].ID)
	require.ErrorIs(t, err, ErrPictureFailed)
	c.Advance(time.Hour)
	_, err = e.ProfilePicture(ctx, chats[1].ID)
	require.ErrorIs(t, err, ErrPictureFailed)
	e.pictures.mu.Lock()
	defer e.pictures.mu.Unlock()
	require.Len(t, e.pictures.failed, 1, "a failure past its wait is forgotten")
	require.Empty(t, e.pictures.locks, "no one holds a lock for a chat")
}

// A fast scroll after a login asks for hundreds of pictures: the network is asked a few at once and then slowly.
func TestPictureFetchesArePacedAndTheRestWaitForTheirTurn(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	const people = 12
	var ids []string
	for i := range people {
		peer := fmt.Sprintf("p%d-id", i)
		net.SetAvatar(peer, []byte("x"))
		net.AddChat(fmt.Sprintf("p%d", i), fakenet.ChatSpec{Direct: true, Peer: peer})
		net.Deliver(fmt.Sprintf("p%d", i), fmt.Sprintf("m%d", i), peer, "hi")
	}
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	require.Len(t, chats, people)
	for _, ch := range chats {
		ids = append(ids, ch.ID)
	}
	before := net.AvatarFetches()
	paced := 0
	for _, id := range ids {
		if _, err := e.ProfilePicture(ctx, id); errors.Is(err, ErrPictureFailed) {
			// The app tells "ask again" from a failure by this code, not by the words after it.
			require.ErrorIs(t, err, ErrPictureRate)
			require.Contains(t, err.Error(), CodePictureRate)
			paced++
		} else {
			require.NoError(t, err)
		}
	}
	require.Equal(t, before+pictureBurst, net.AvatarFetches(), "only a burst goes out at once")
	require.Equal(t, people-pictureBurst, paced, "the others are told to ask again")
	c.Advance(pictureGap)
	_, err = e.ProfilePicture(ctx, ids[len(ids)-1])
	require.NoError(t, err)
	require.Equal(t, before+pictureBurst+1, net.AvatarFetches(), "one more per gap")
}

// A picture asked for while the engine cannot ask the network is not a failure of the picture.
func TestPictureAskedForWhileStoppedIsNotRememberedAsFailedNorPaced(t *testing.T) {
	e, net, chat := chatWithPicture(t, []byte("png-bytes"))
	e.haltUntilRestart("test")
	for range pictureBurst + 2 {
		_, err := e.ProfilePicture(ctx, chat.ID)
		require.ErrorIs(t, err, ErrStopped)
		require.NotErrorIs(t, err, ErrPictureFailed)
	}
	require.NoError(t, e.Reconnect())
	<-e.Started()
	path, err := e.ProfilePicture(ctx, chat.ID)
	require.NoError(t, err)
	require.NotEmpty(t, path)
	require.NotZero(t, net.AvatarFetches())
}
