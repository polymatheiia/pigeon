package core

import (
	"fmt"
	"slices"
	"sync"
	"testing"
	"time"

	"github.com/stretchr/testify/require"

	"unifiedmessenger/engine/fakenet"
	"unifiedmessenger/engine/store"
)

// scheduledChat makes a chat by an incoming message and returns its ID.
func scheduledChat(t *testing.T, e *Engine, net *fakenet.Network, chatID string) string {
	t.Helper()
	net.Deliver(chatID, "in-"+chatID, "bob", "hi")
	chats, err := e.Chats(ctx)
	require.NoError(t, err)
	for _, c := range chats {
		if c.Name == chatID {
			return c.ID
		}
	}
	t.Fatalf("no chat %s", chatID)
	return ""
}

func schedule(t *testing.T, e *Engine, chatID, text string, at int64) store.Scheduled {
	t.Helper()
	m, err := e.Schedule(ctx, chatID, text, at)
	require.NoError(t, err)
	return m
}

func one(t *testing.T, e *Engine) store.Scheduled {
	t.Helper()
	list, err := e.ScheduledMessages(ctx)
	require.NoError(t, err)
	require.Len(t, list, 1)
	return list[0]
}

func TestScheduledSendsOnTimeOnceAndIsGone(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	schedule(t, e, chatID, "later", c.MS()+60_000)
	require.NoError(t, e.RunDue(ctx))
	require.Empty(t, net.Sent(), "not yet")
	c.Advance(time.Minute)
	require.NoError(t, e.RunDue(ctx))
	require.NoError(t, e.RunDue(ctx))
	require.Equal(t, []string{"later"}, net.Sent())
	list, err := e.ScheduledMessages(ctx)
	require.NoError(t, err)
	require.Empty(t, list)
	require.Equal(t, "later", messages(t, e, chatID)[1].Body)
}

func TestScheduledUnderAnHourLateStillSends(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	schedule(t, e, chatID, "late but fine", c.MS()+1000)
	c.Advance(time.Hour)
	require.NoError(t, e.RunDue(ctx))
	require.Equal(t, []string{"late but fine"}, net.Sent())
}

func TestScheduledOverAnHourLateWaitsAndAsksOnce(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	schedule(t, e, chatID, "too late", c.MS()+1000)
	c.Advance(time.Hour + 2*time.Second)
	require.NoError(t, e.RunDue(ctx))
	require.Empty(t, net.Sent())
	m := one(t, e)
	require.Equal(t, store.StateLate, m.State)
	need, err := e.ScheduledNotices(ctx)
	require.NoError(t, err)
	require.Len(t, need, 1)
	require.NoError(t, e.ScheduledNoticed(ctx, m.ID))
	need, err = e.ScheduledNotices(ctx)
	require.NoError(t, err)
	require.Empty(t, need)
	require.NoError(t, e.RunDue(ctx))
	c.Advance(24 * time.Hour)
	require.NoError(t, e.RunDue(ctx))
	require.Empty(t, net.Sent(), "it waits for the owner")
}

func TestLateOneCanBeSentNowMovedOrDeleted(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	for _, text := range []string{"send me", "move me", "drop me"} {
		schedule(t, e, chatID, text, c.MS()+1000)
	}
	c.Advance(2 * time.Hour)
	require.NoError(t, e.RunDue(ctx))
	list, err := e.ScheduledMessages(ctx)
	require.NoError(t, err)
	require.Len(t, list, 3)
	byBody := map[string]string{}
	for _, m := range list {
		require.Equal(t, store.StateLate, m.State)
		byBody[m.Body] = m.ID
	}
	_, err = e.SendScheduledNow(ctx, byBody["send me"])
	require.NoError(t, err)
	require.NoError(t, e.MoveScheduled(ctx, byBody["move me"], c.MS()+60_000))
	require.NoError(t, e.CancelScheduled(ctx, byBody["drop me"]))
	require.Equal(t, []string{"send me"}, net.Sent())
	c.Advance(time.Minute)
	require.NoError(t, e.RunDue(ctx))
	require.Equal(t, []string{"send me", "move me"}, net.Sent())
	list, _ = e.ScheduledMessages(ctx)
	require.Empty(t, list)
}

func TestScheduledOnAStoppedNetworkWaitsAndSendNowRefuses(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	schedule(t, e, chatID, "stopped", c.MS()+1000)
	e.halt("checkpoint")
	c.Advance(time.Minute)
	require.NoError(t, e.RunDue(ctx))
	m := one(t, e)
	require.Equal(t, store.StateLate, m.State, "a stopped network counts as too late")
	_, err := e.SendScheduledNow(ctx, m.ID)
	require.ErrorIs(t, err, ErrHalted)
	require.Equal(t, store.StateLate, one(t, e).State, "refused before it was sent, so still waiting")
	require.Empty(t, net.Sent())
}

func TestScheduledOnALoggedOutNetworkWaits(t *testing.T) {
	dir, net, c := t.TempDir(), fakenet.New(), newClock()
	e := openClock(t, dir, net, c, nil)
	require.NoError(t, e.st.UpsertChat(ctx, store.Chat{ID: "!x:local", Name: "X"}))
	schedule(t, e, "!x:local", "nobody home", c.MS()+1000)
	c.Advance(time.Minute)
	require.NoError(t, e.RunDue(ctx))
	require.Equal(t, store.StateLate, one(t, e).State)
	require.Empty(t, net.Sent())
}

func TestStillConnectingWaitsUntilTheHourIsOut(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	schedule(t, e, chatID, "wait", c.MS()+1000)
	c.Advance(time.Minute)
	e.mu.Lock()
	e.started = make(chan struct{})
	e.mu.Unlock()
	require.NoError(t, e.RunDue(ctx))
	require.Equal(t, store.StateScheduled, one(t, e).State)
	require.Empty(t, net.Sent())
	c.Advance(2 * time.Hour)
	require.NoError(t, e.RunDue(ctx))
	require.Equal(t, store.StateLate, one(t, e).State)
	require.Empty(t, net.Sent())
}

func TestScheduledSurvivesARestartAndSendsOnce(t *testing.T) {
	e, net, dir, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	schedule(t, e, chatID, "after reboot", c.MS()+60_000)
	e.Close()
	c.Advance(10 * time.Minute)
	e = openClock(t, dir, net, c, nil)
	require.NoError(t, e.RunDue(ctx))
	e.Close()
	e = openClock(t, dir, net, c, nil)
	require.NoError(t, e.RunDue(ctx))
	require.Equal(t, []string{"after reboot"}, net.Sent())
}

func TestScheduledAfterAnOvernightRestartAsks(t *testing.T) {
	e, net, dir, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	schedule(t, e, chatID, "slept through", c.MS()+60_000)
	e.Close()
	c.Advance(9 * time.Hour)
	e = openClock(t, dir, net, c, nil)
	require.NoError(t, e.RunDue(ctx))
	require.Equal(t, store.StateLate, one(t, e).State)
	require.Empty(t, net.Sent())
}

func TestTwoRunnersSendOnce(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	schedule(t, e, chatID, "once", c.MS()+1000)
	c.Advance(time.Minute)
	var wg sync.WaitGroup
	for range 8 {
		wg.Add(1)
		go func() {
			defer wg.Done()
			require.NoError(t, e.RunDue(ctx))
		}()
	}
	wg.Wait()
	require.Equal(t, []string{"once"}, net.Sent())
}

func TestSendNowRacingTheTimerSendsOnce(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	m := schedule(t, e, chatID, "once", c.MS()+1000)
	c.Advance(time.Minute)
	var wg sync.WaitGroup
	for range 4 {
		wg.Add(2)
		go func() { defer wg.Done(); _ = e.RunDue(ctx) }()
		go func() { defer wg.Done(); _, _ = e.SendScheduledNow(ctx, m.ID) }()
	}
	wg.Wait()
	require.Equal(t, []string{"once"}, net.Sent())
}

func TestProcessDyingMidSendNeverSendsAgain(t *testing.T) {
	e, net, dir, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	m := schedule(t, e, chatID, "maybe", c.MS()+1000)
	claimed, err := e.st.ClaimScheduled(ctx, m.ID)
	require.NoError(t, err)
	require.True(t, claimed)
	e.Close()
	c.Advance(time.Minute)
	e = openClock(t, dir, net, c, nil)
	require.NoError(t, e.RunDue(ctx))
	got := one(t, e)
	require.Equal(t, store.StateUnknown, got.State)
	_, err = e.SendScheduledNow(ctx, m.ID)
	require.ErrorIs(t, err, store.ErrScheduledSent)
	require.ErrorIs(t, e.EditScheduled(ctx, m.ID, "x"), store.ErrScheduledSent)
	require.Empty(t, net.Sent())
	need, err := e.ScheduledNotices(ctx)
	require.NoError(t, err)
	require.Len(t, need, 1, "the app says it may not have gone")
	require.NoError(t, e.CancelScheduled(ctx, m.ID))
}

func TestUnknownResultIsNotSentAgain(t *testing.T) {
	e, net, dir, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	net.TimeoutSends(true)
	schedule(t, e, chatID, "who knows", c.MS()+1000)
	c.Advance(time.Minute)
	require.NoError(t, e.RunDue(ctx))
	require.Eventually(t, func() bool { return messages(t, e, chatID)[1].Status == "unknown" }, 5*time.Second, 10*time.Millisecond)
	net.TimeoutSends(false)
	require.NoError(t, e.RunDue(ctx))
	e.Close()
	e = openClock(t, dir, net, c, nil)
	require.NoError(t, e.RunDue(ctx))
	require.Empty(t, net.Sent(), "the network never confirmed, and nothing is sent twice")
	list, _ := e.ScheduledMessages(ctx)
	require.Empty(t, list)
}

func TestRefusedSendIsNotRetried(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	net.FailSends(true)
	schedule(t, e, chatID, "refused", c.MS()+1000)
	c.Advance(time.Minute)
	require.NoError(t, e.RunDue(ctx))
	require.Eventually(t, func() bool { return messages(t, e, chatID)[1].Status == "failed" }, 5*time.Second, 10*time.Millisecond)
	net.FailSends(false)
	c.Advance(time.Hour)
	require.NoError(t, e.RunDue(ctx))
	require.Empty(t, net.Sent())
}

func TestRefusedBeforeItLeftIsFailedAndNotRetried(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	schedule(t, e, chatID, "a request now", c.MS()+1000)
	require.NoError(t, e.st.SetRequest(ctx, chatID, true))
	c.Advance(time.Minute)
	require.NoError(t, e.RunDue(ctx))
	m := one(t, e)
	require.Equal(t, store.StateFailed, m.State)
	require.NotEmpty(t, m.Detail)
	require.NoError(t, e.RunDue(ctx))
	require.Empty(t, net.Sent())
	need, _ := e.ScheduledNotices(ctx)
	require.Len(t, need, 1)
}

func TestEditMoveAndCancelBeforeTheTime(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	a := schedule(t, e, chatID, "edit me", c.MS()+1000)
	b := schedule(t, e, chatID, "later", c.MS()+1000)
	d := schedule(t, e, chatID, "never", c.MS()+1000)
	require.NoError(t, e.EditScheduled(ctx, a.ID, "edited"))
	require.NoError(t, e.MoveScheduled(ctx, b.ID, c.MS()+3_600_000))
	require.NoError(t, e.CancelScheduled(ctx, d.ID))
	c.Advance(time.Minute)
	require.NoError(t, e.RunDue(ctx))
	require.Equal(t, []string{"edited"}, net.Sent())
	require.ErrorIs(t, e.MoveScheduled(ctx, b.ID, c.MS()-5), ErrPast)
	c.Advance(time.Hour)
	require.NoError(t, e.RunDue(ctx))
	require.Equal(t, []string{"edited", "later"}, net.Sent())
}

func TestScheduleChecksWhatItIsGiven(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	_, err := e.Schedule(ctx, chatID, "x", c.MS())
	require.ErrorIs(t, err, ErrPast)
	_, err = e.Schedule(ctx, chatID, "   ", c.MS()+1000)
	require.ErrorIs(t, err, ErrEmpty)
	_, err = e.Schedule(ctx, "!nope:local", "x", c.MS()+1000)
	require.ErrorIs(t, err, ErrUnknownChat)
	require.NoError(t, e.st.SetRequest(ctx, chatID, true))
	_, err = e.Schedule(ctx, chatID, "x", c.MS()+1000)
	require.ErrorIs(t, err, ErrRequest)
	list, _ := e.ScheduledMessages(ctx)
	require.Empty(t, list)
}

func TestScheduledGoesToTheChosenChatOfALinkedPerson(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	first := scheduledChat(t, e, net, "c1")
	second := scheduledChat(t, e, net, "c2")
	p1, err := e.st.LinkChat(ctx, store.NetworkMessenger, first, false)
	require.NoError(t, err)
	p2, err := e.st.LinkChat(ctx, store.NetworkMessenger, second, false)
	require.NoError(t, err)
	require.NoError(t, e.st.MergePersons(ctx, p1, p2))
	schedule(t, e, second, "for the second", c.MS()+1000)
	c.Advance(time.Minute)
	require.NoError(t, e.RunDue(ctx))
	require.Len(t, messages(t, e, first), 1, "nothing for the other chat of the person")
	require.Equal(t, "for the second", messages(t, e, second)[1].Body)
}

func TestScheduleRecordsTheNetworkItGoesTo(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	m := schedule(t, e, chatID, "hi", c.MS()+1000)
	require.Equal(t, store.NetworkMessenger, m.Network)
	require.Equal(t, store.StateScheduled, m.State)
}

func TestNextDueCountsScheduledMessages(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	require.NoError(t, e.Snooze(ctx, mref("x"), c.MS()+90_000))
	schedule(t, e, chatID, "soon", c.MS()+30_000)
	next, found, err := e.NextDueMS(ctx)
	require.NoError(t, err)
	require.True(t, found)
	require.Equal(t, c.MS()+30_000, next)
}

func TestNextDueNeverNamesThePastWhileADueMessageWaitsForTheNetwork(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	schedule(t, e, chatID, "wait", c.MS()+1000)
	c.Advance(time.Minute)
	e.mu.Lock()
	e.started = make(chan struct{})
	e.mu.Unlock()
	require.NoError(t, e.RunDue(ctx))
	require.Equal(t, store.StateScheduled, one(t, e).State, "still waiting")
	next, found, err := e.NextDueMS(ctx)
	require.NoError(t, err)
	require.True(t, found)
	require.Greater(t, next, c.MS(), "an alarm in the past would fire at once, again and again")
	require.LessOrEqual(t, next, c.MS()+dueBackoff.Milliseconds())
}

func TestNextDueKeepsATimeThatIsStillAhead(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	schedule(t, e, chatID, "soon", c.MS()+5000)
	next, _, err := e.NextDueMS(ctx)
	require.NoError(t, err)
	require.Equal(t, c.MS()+5000, next)
}

func TestDueMessagesAreSentApartNotBackToBack(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	e.due.gap = 150 * time.Millisecond
	chatID := scheduledChat(t, e, net, "c1")
	for _, text := range []string{"one", "two", "three"} {
		schedule(t, e, chatID, text, c.MS()+1000)
	}
	c.Advance(time.Minute)
	start := time.Now()
	require.NoError(t, e.RunDue(ctx))
	require.ElementsMatch(t, []string{"one", "two", "three"}, net.Sent())
	require.GreaterOrEqual(t, time.Since(start), 2*e.due.gap, "a gap between each two sends")
}

// The gap between sends can be long: lateness is judged when a message is about to go, not when the run began.
func TestAMessageThatBecomesAnHourLateDuringTheGapIsHeldNotSent(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	e.due.gap = 300 * time.Millisecond
	chatID := scheduledChat(t, e, net, "c1")
	schedule(t, e, chatID, "first", c.MS()+1000)
	second := schedule(t, e, chatID, "second", c.MS()+2000)
	c.Advance(2*time.Second + 59*time.Minute) // both due, the second one 58 minutes late
	done := make(chan error, 1)
	go func() { done <- e.RunDue(ctx) }()
	require.Eventually(t, func() bool { return len(net.Sent()) == 1 }, 5*time.Second, time.Millisecond)
	c.Advance(5 * time.Minute) // the gap is over: it is now over an hour late
	require.NoError(t, <-done)
	require.Equal(t, []string{"first"}, net.Sent())
	got, found, err := e.st.ScheduledByID(ctx, second.ID)
	require.NoError(t, err)
	require.True(t, found)
	require.Equal(t, store.StateLate, got.State)
}

// "Send now" does not wait for a whole batch and its gaps.
func TestSendNowDoesNotWaitForARunsGaps(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	e.due.gap = 600 * time.Millisecond
	chatID := scheduledChat(t, e, net, "c1")
	for _, text := range []string{"one", "two", "three"} {
		schedule(t, e, chatID, text, c.MS()+1000)
	}
	later := schedule(t, e, chatID, "now please", c.MS()+10*60_000)
	c.Advance(2 * time.Second)
	done := make(chan error, 1)
	go func() { done <- e.RunDue(ctx) }()
	require.Eventually(t, func() bool { return len(net.Sent()) == 1 }, 5*time.Second, time.Millisecond)
	start := time.Now()
	_, err := e.SendScheduledNow(ctx, later.ID)
	require.NoError(t, err)
	require.Less(t, time.Since(start), 300*time.Millisecond, "waited for the run's gaps")
	require.NoError(t, <-done)
	require.Len(t, net.Sent(), 4)
}

// The valve refuses before anything is sent, and a refusal that passes is not a failure of the message.
func TestScheduledUnderAFullSendValveStaysScheduledAndGoesLater(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	for i := range sendsPerMinute {
		_, err := e.Send(ctx, chatID, fmt.Sprintf("m%d", i))
		require.NoError(t, err)
	}
	m := schedule(t, e, chatID, "due", c.MS()+1000)
	c.Advance(2 * time.Second)
	require.NoError(t, e.RunDue(ctx), "a full valve is no error of the run")
	got, found, err := e.st.ScheduledByID(ctx, m.ID)
	require.NoError(t, err)
	require.True(t, found)
	require.Equal(t, store.StateScheduled, got.State)
	require.False(t, slices.Contains(net.Sent(), "due"))
	notices, err := e.ScheduledNotices(ctx)
	require.NoError(t, err)
	require.Empty(t, notices)
	c.Advance(time.Minute)
	require.NoError(t, e.RunDue(ctx))
	require.True(t, slices.Contains(net.Sent(), "due"))
}

// A scheduled message is sent without the owner looking at the chat: the network must not read that as "seen".
func TestScheduledSendIntoAnUnreadChatSendsNoReadReceipt(t *testing.T) {
	e, net, _, c, _ := loggedInClock(t)
	chatID := scheduledChat(t, e, net, "c1")
	time.Sleep(20 * time.Millisecond)
	schedule(t, e, chatID, "later", c.MS()+1000)
	c.Advance(2 * time.Second)
	require.NoError(t, e.RunDue(ctx))
	require.Equal(t, []string{"later"}, net.Sent())
	require.Empty(t, net.ImplicitReceipts(), "the incoming message was not seen")
	require.Empty(t, net.ReadReceipts())
	chat := onlyChat(t, e)
	require.True(t, chat.Unread)
}
