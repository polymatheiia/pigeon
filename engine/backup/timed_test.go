package backup

import (
	"testing"
	"time"

	"github.com/stretchr/testify/require"
)

func (e *env) bodies(chat string, ts int64) []string {
	p, _ := e.readMonth(chat, ts)
	var out []string
	for _, m := range p.Messages {
		out = append(out, m.Body)
	}
	return out
}

func timedEnv(t *testing.T) (e *env, ts, later int64) {
	e = newEnv(t)
	ts, later = e.clock.UnixMilli(), time.Now().Add(1000*time.Hour).UnixMilli()
	e.chat("c1", "Bob")
	e.msg("m1", "c1", "stays", ts)
	e.msg("m2", "c1", "goes", ts+1)
	must(t, e.st.SetTimed(ctx, "m2", later))
	return e, ts, later
}

func TestMessagesThatDisappearAreLeftOut(t *testing.T) {
	e, ts, _ := timedEnv(t)
	e.run(nil)
	require.Equal(t, []string{"stays"}, e.bodies("c1", ts))
	require.Zero(t, e.run(nil).Written)
}

func TestTurningItOffTakesThemOutAgain(t *testing.T) {
	e, ts, _ := timedEnv(t)
	e.timed = true
	path := e.file("m3", "c1", "picture", ts+2)
	require.NotEmpty(t, path)
	must(t, e.st.SetTimed(ctx, "m3", time.Now().Add(1000*time.Hour).UnixMilli()))
	e.run(nil)
	require.Len(t, e.bodies("c1", ts), 3)
	require.Zero(t, e.run(nil).Written)
	before := len(e.files())
	e.timed = false
	e.run(nil)
	require.Equal(t, []string{"stays"}, e.bodies("c1", ts))
	require.Len(t, e.files(), before-1, "the file of the message is gone too")
}

// A phone that lost the messages, but not the backup's key, still takes them out of the backup.
func TestTheyLeaveAlthoughTheStoreNoLongerHasThem(t *testing.T) {
	e, ts, _ := timedEnv(t)
	e.timed = true
	e.run(nil)
	e.st = newStore(t)
	e.timed = false
	e.run(nil)
	require.Equal(t, []string{"stays"}, e.bodies("c1", ts))
}

func TestAnExpiredOneLeavesTheBackup(t *testing.T) {
	e, ts, _ := timedEnv(t)
	e.timed = true
	must(t, e.st.SetTimed(ctx, "m2", e.clock.Add(90*time.Minute).UnixMilli()))
	e.run(nil)
	require.Len(t, e.bodies("c1", ts), 2)
	e.run(nil)
	require.Equal(t, []string{"stays"}, e.bodies("c1", ts))
}

// Restore always drops a message whose time has not started: it is not stored.
func TestOneWhoseTimeHasNotStartedWaits(t *testing.T) {
	e, ts, later := timedEnv(t)
	e.timed = true
	e.run(nil)
	before := len(e.files())
	e.file("m3", "c1", "picture", ts+2)
	must(t, e.st.SetTimed(ctx, "m3", 0))
	e.run(nil)
	require.Len(t, e.bodies("c1", ts), 2)
	require.Len(t, e.files(), before, "nor its file")

	must(t, e.st.SetTimed(ctx, "m3", later))
	e.run(nil)
	require.Len(t, e.bodies("c1", ts), 3)
	require.Len(t, e.files(), before+1)

	// As an earlier version left it in a backup.
	must(t, e.st.SetTimed(ctx, "m3", 0))
	e.run(nil)
	require.Len(t, e.bodies("c1", ts), 2)
	require.Len(t, e.files(), before)
}

func TestRestoreKeepsTheTimeAndLeavesExpiredOnesOut(t *testing.T) {
	e, ts, later := timedEnv(t)
	e.timed = true
	e.msg("m3", "c1", "over", ts+2)
	// Not over by the run's clock, over by the time of the restore.
	must(t, e.st.SetTimed(ctx, "m3", 1))
	e.msg("m4", "c1", "never started", ts+3)
	must(t, e.st.SetTimed(ctx, "m4", 0))
	e.run(nil)
	fresh := newStore(t)
	_, err := Restore(ctx, fresh, e.folder, "correct horse", e.media, e.tmp, "", false)
	must(t, err)
	list, err := fresh.Messages(ctx, "c1", later, "", 50)
	must(t, err)
	var bodies []string
	for _, m := range list {
		bodies = append(bodies, m.Body)
	}
	require.ElementsMatch(t, []string{"stays", "goes"}, bodies)
	gone, err := fresh.Expired(ctx, later)
	must(t, err)
	require.Len(t, gone, 1)
	require.Equal(t, "m2", gone[0].ID)
}
