package mobile

import (
	"os"
	"path/filepath"
	"slices"
	"testing"
	"time"

	"github.com/stretchr/testify/require"
	"maunium.net/go/mautrix/bridgev2/status"

	"pigeon/engine/fakenet"
)

// The contract: what the app may rely on from an engine, as the Session says it in JSON. The Kotlin side runs the
// same scenarios (same names, same data) on FakeEngineApi in EngineContractTest.kt, so a screen tested on the
// fake meets what the engine does. Change a scenario here and there together.

// pageSize is the engine's page; the Kotlin fake has a smaller one and its contract reads the size it says.
const contractPage = 50

type contractWorld struct {
	t      *testing.T
	s      *Session
	net    *fakenet.Network
	events *listener
	ids    map[string]string
}

func newContract(t *testing.T) *contractWorld {
	s, net, events := openFake(t)
	require.NoError(t, net.AddLogin(t.Context()))
	return &contractWorld{t: t, s: s, net: net, events: events, ids: map[string]string{}}
}

// chat adds a one-to-one chat of that name and returns its ID.
func (w *contractWorld) chat(name string, spec fakenet.ChatSpec) string {
	w.t.Helper()
	spec.Direct = true
	w.net.AddChat(name, spec)
	require.Eventually(w.t, func() bool {
		payload, err := w.s.Chats()
		for _, chat := range decode[[]object](w.t, payload, err) {
			if chat["name"] == name {
				w.ids[name] = chat["id"].(string)
			}
		}
		return w.ids[name] != ""
	}, 5*time.Second, 10*time.Millisecond)
	return w.ids[name]
}

// say delivers a message stamped at the time and waits until the engine has stored it.
func (w *contractWorld) say(name, label, body string, atMS int64, fromMe bool) {
	w.t.Helper()
	w.net.DeliverAt(name, label, "bob", body, time.UnixMilli(atMS), fromMe)
	chat := w.ids[name]
	require.Eventually(w.t, func() bool {
		if chat == "" {
			payload, err := w.s.Chats()
			for _, c := range decode[[]object](w.t, payload, err) {
				if c["name"] == name {
					w.ids[name], chat = c["id"].(string), c["id"].(string)
				}
			}
		}
		return chat != "" && slices.ContainsFunc(w.all(chat), func(m object) bool { return m["body"] == body })
	}, 5*time.Second, 10*time.Millisecond)
}

func (w *contractWorld) all(chat string) []object {
	// A page of the newest, then back: the whole thing.
	var out []object
	beforeMS, beforeID := int64(0), ""
	for {
		payload, err := w.s.Messages(chat, beforeMS, beforeID)
		page := decode[[]object](w.t, payload, err)
		if len(page) == 0 {
			return out
		}
		out = append(page, out...)
		beforeMS, beforeID = int64(page[0]["timestampMS"].(float64)), page[0]["id"].(string)
	}
}

func (w *contractWorld) page(chat string, beforeMS int64, beforeID string) []object {
	w.t.Helper()
	payload, err := w.s.Messages(chat, beforeMS, beforeID)
	return decode[[]object](w.t, payload, err)
}

func bodies(list []object) []string {
	out := []string{}
	for _, m := range list {
		out = append(out, m["body"].(string))
	}
	return out
}

func (w *contractWorld) chatState(chat string) object {
	w.t.Helper()
	payload, err := w.s.Chats()
	for _, c := range decode[[]object](w.t, payload, err) {
		if c["id"] == chat {
			return c
		}
	}
	w.t.Fatalf("no chat %s", chat)
	return nil
}

func (w *contractWorld) count(kind string) int {
	n := 0
	for _, p := range w.events.all() {
		if decode[object](w.t, p, nil)["type"] == kind {
			n++
		}
	}
	return n
}

func TestContractMessagesAreOldestFirstAndEmptyForAnUnknownChat(t *testing.T) {
	w := newContract(t)
	chat := w.chat("anna", fakenet.ChatSpec{})
	w.say("anna", "a", "first", 1_000, false)
	w.say("anna", "c", "third", 3_000, true)
	w.say("anna", "b", "second", 2_000, false)

	list := w.page(chat, 0, "")
	require.Equal(t, []string{"first", "second", "third"}, bodies(list))
	require.EqualValues(t, 1_000, list[0]["timestampMS"])
	require.Equal(t, chat, list[0]["chatID"])
	require.Equal(t, []bool{false, false, true}, []bool{list[0]["fromMe"].(bool), list[1]["fromMe"].(bool), list[2]["fromMe"].(bool)})
	for _, key := range []string{"id", "senderID", "senderName", "status", "body", "timestampMS", "fromMe", "chatID"} {
		require.Contains(t, list[0], key)
	}
	require.Equal(t, "[]", func() string { p, err := w.s.Messages("!nothing:local", 0, ""); require.NoError(t, err); return p }())
}

func TestContractACursorTakesWhatIsOlderByTimeThenID(t *testing.T) {
	w := newContract(t)
	chat := w.chat("anna", fakenet.ChatSpec{})
	w.say("anna", "a", "one", 1_000, false)
	w.say("anna", "b", "two", 2_000, false)
	w.say("anna", "c", "three", 2_000, false)
	w.say("anna", "d", "four", 2_000, false)
	w.say("anna", "e", "five", 3_000, false)

	all := w.page(chat, 0, "")
	require.Len(t, all, 5)
	// Whatever the IDs are, the order is time, then ID.
	for i := 1; i < len(all); i++ {
		a, b := all[i-1], all[i]
		require.True(t, a["timestampMS"].(float64) < b["timestampMS"].(float64) ||
			(a["timestampMS"] == b["timestampMS"] && a["id"].(string) < b["id"].(string)), "order at %d", i)
	}
	// A cursor with an ID is exclusive: everything before that message in that order, and no more.
	for i, m := range all {
		got := w.page(chat, int64(m["timestampMS"].(float64)), m["id"].(string))
		require.Equal(t, bodies(all[:i]), bodies(got), "cursor at %s", m["body"])
	}
	// Without an ID, everything strictly older than the time.
	require.Equal(t, []string{"one"}, bodies(w.page(chat, 2_000, "")))
	require.Equal(t, bodies(all[:4]), bodies(w.page(chat, 3_000, "")))
	require.Empty(t, w.page(chat, 1_000, ""))
	// A zero time is the newest page whatever ID comes with it.
	require.Equal(t, bodies(all), bodies(w.page(chat, 0, all[2]["id"].(string))))
}

func TestContractAPageIsTheNewestBeforeTheCursorAndWalkingBackSkipsNone(t *testing.T) {
	w := newContract(t)
	chat := w.chat("anna", fakenet.ChatSpec{})
	// Pairs stamped alike, so some page boundary falls between two of one millisecond.
	total := contractPage + 5
	for i := 0; i < total; i++ {
		w.net.DeliverAt("anna", "m"+twoDigits(i), "bob", "msg "+twoDigits(i), time.UnixMilli(10_000+int64(i/2)*1000), false)
	}
	require.Eventually(t, func() bool { return len(w.all(chat)) == total }, 10*time.Second, 20*time.Millisecond)

	first := w.page(chat, 0, "")
	require.Len(t, first, contractPage)
	require.Equal(t, "msg "+twoDigits(total-1), first[len(first)-1]["body"], "the newest page ends with the newest")
	var walked []string
	beforeMS, beforeID := int64(0), ""
	for {
		page := w.page(chat, beforeMS, beforeID)
		if len(page) == 0 {
			break
		}
		walked = append(bodies(page), walked...)
		beforeMS, beforeID = int64(page[0]["timestampMS"].(float64)), page[0]["id"].(string)
	}
	var want []string
	for i := 0; i < total; i++ {
		want = append(want, "msg "+twoDigits(i))
	}
	slices.Sort(want)
	sorted := slices.Clone(walked)
	slices.Sort(sorted)
	require.Equal(t, want, sorted, "every message once")
	require.Len(t, walked, total)
}

func twoDigits(i int) string { return string(rune('0'+i/10)) + string(rune('0'+i%10)) }

func TestContractSendKeepsTheMessageAsSentAndReturnsItsID(t *testing.T) {
	w := newContract(t)
	chat := w.chat("anna", fakenet.ChatSpec{})
	w.say("anna", "a", "hello", 1_000, false)
	id, err := w.s.Send(chat, "yo")
	require.NoError(t, err)
	list := w.page(chat, 0, "")
	last := list[len(list)-1]
	require.Equal(t, id, last["id"])
	require.Equal(t, "yo", last["body"])
	require.Equal(t, true, last["fromMe"])
	require.Equal(t, "sent", last["status"])
	require.Equal(t, "yo", w.chatState(chat)["preview"])
	_, err = w.s.Send("!nothing:local", "x")
	require.Error(t, err)
}

func TestContractMarkReadClearsUnreadAndSaysSoOnce(t *testing.T) {
	w := newContract(t)
	chat := w.chat("anna", fakenet.ChatSpec{})
	w.say("anna", "a", "hello", 1_000, false)
	require.Equal(t, true, w.chatState(chat)["unread"])
	before := w.count("read")
	require.NoError(t, w.s.MarkRead(chat))
	require.Equal(t, false, w.chatState(chat)["unread"])
	require.Equal(t, before+1, w.count("read"))
	require.NoError(t, w.s.MarkRead(chat))
	require.Equal(t, before+1, w.count("read"), "nothing changed, nothing said")
	require.Error(t, w.s.MarkRead("!nothing:local"))
}

func TestContractSearchFindsChatsByNameAndMessagesByTextNewestFirst(t *testing.T) {
	w := newContract(t)
	hello := w.chat("hello anna", fakenet.ChatSpec{})
	bob := w.chat("bob", fakenet.ChatSpec{})
	req := w.chat("hello stranger", fakenet.ChatSpec{Request: true})
	w.say("bob", "b1", "Hello there", 5_000, false)
	w.say("bob", "b2", "Caf\u00e9 au lait", 1_500, false)
	w.say("hello anna", "a1", "see you", 2_000, true)
	w.say("hello stranger", "r1", "hello hello", 9_000, false)

	search := func(q string) []object {
		payload, err := w.s.SearchAll(q)
		return decode[[]object](t, payload, err)
	}
	hits := search("HELLO")
	// Newest first; the request chat and its message are not searched.
	require.Len(t, hits, 2)
	require.Equal(t, "message", hits[0]["kind"])
	require.Equal(t, bob, hits[0]["chatID"])
	require.Equal(t, "Hello there", hits[0]["text"])
	require.EqualValues(t, 5_000, hits[0]["timestampMS"])
	require.Equal(t, false, hits[0]["fromMe"])
	require.Equal(t, "chat", hits[1]["kind"])
	require.Equal(t, hello, hits[1]["chatID"])
	require.Equal(t, "hello anna", hits[1]["chatName"])
	require.Equal(t, "", hits[1]["messageID"])
	for _, key := range []string{"kind", "chatID", "chatName", "isGroup", "messageID", "text", "timestampMS", "fromMe"} {
		require.Contains(t, hits[0], key)
	}
	require.NotContains(t, bodies2(hits), req)
	// Words start with the term; a term in the middle of a word is no match; every term must match.
	require.Len(t, search("the"), 1)
	require.Empty(t, search("ere"))
	require.Len(t, search("hello there"), 1)
	require.Empty(t, search("hello zzz"))
	require.Len(t, search("CAFE"), 1, "accents do not matter")
	require.Len(t, search("caf\u00e9"), 1)
	require.Equal(t, []object{}, search("   "))
	require.Equal(t, []object{}, search(""))
	require.Equal(t, []object{}, search("zzz"))
}

func bodies2(hits []object) []string {
	out := []string{}
	for _, h := range hits {
		out = append(out, h["chatID"].(string))
	}
	return out
}

func TestContractPinsAndSnoozes(t *testing.T) {
	w := newContract(t)
	now := time.Now().UnixMilli()
	state := func() object {
		payload, err := w.s.OrganiseState()
		return decode[object](t, payload, err)
	}
	require.Equal(t, object{"pinned": []any{}, "snoozed": []any{}}, state())

	organised := w.count("organise")
	require.NoError(t, w.s.Pin("telegram", "t1", true))
	require.NoError(t, w.s.Pin("telegram", "t1", true), "pinning twice is one pin")
	require.NoError(t, w.s.Pin("whatsapp1", "w1", true))
	require.Equal(t, []any{object{"network": "telegram", "chatID": "t1"}, object{"network": "whatsapp1", "chatID": "w1"}}, state()["pinned"])
	require.Greater(t, w.count("organise"), organised)
	require.NoError(t, w.s.Pin("telegram", "t1", false))
	require.NoError(t, w.s.Pin("telegram", "t1", false), "unpinning what is not pinned is fine")
	require.Equal(t, []any{object{"network": "whatsapp1", "chatID": "w1"}}, state()["pinned"])

	require.Error(t, w.s.Snooze("telegram", "t1", now-1000), "the past")
	require.NoError(t, w.s.Snooze("telegram", "t1", now+3_600_000))
	snoozed := state()["snoozed"].([]any)
	require.Len(t, snoozed, 1)
	require.Equal(t, object{"network": "telegram", "chatID": "t1", "untilMS": float64(now + 3_600_000), "woken": false}, snoozed[0])
	require.NoError(t, w.s.Snooze("telegram", "t1", now+7_200_000), "a snooze again moves it")
	require.EqualValues(t, now+7_200_000, state()["snoozed"].([]any)[0].(object)["untilMS"])
	require.Len(t, state()["snoozed"], 1)
	next, err := w.s.NextDueMS()
	require.NoError(t, err)
	require.EqualValues(t, now+7_200_000, next)
	require.NoError(t, w.s.Unsnooze("telegram", "t1"))
	require.NoError(t, w.s.Unsnooze("telegram", "t1"), "ending what is not there is fine")
	require.Empty(t, state()["snoozed"])
}

func TestContractASnoozeThatEndedWakesOnceAndIsRemindedOnce(t *testing.T) {
	w := newContract(t)
	soon := time.Now().Add(300 * time.Millisecond).UnixMilli()
	require.NoError(t, w.s.Snooze("telegram", "t1", soon))
	reminders := func() []object {
		payload, err := w.s.DueReminders()
		return decode[[]object](t, payload, err)
	}
	require.Empty(t, reminders(), "not yet")
	time.Sleep(450 * time.Millisecond)
	due := reminders()
	require.Len(t, due, 1)
	require.Equal(t, "telegram", due[0]["network"])
	require.Equal(t, "t1", due[0]["chatID"])
	payload, err := w.s.OrganiseState()
	require.Equal(t, true, decode[object](t, payload, err)["snoozed"].([]any)[0].(object)["woken"])
	require.Len(t, reminders(), 1, "asking again does not forget it")
	require.NoError(t, w.s.Reminded("telegram", "t1"))
	require.Empty(t, reminders())
	next, err := w.s.NextDueMS()
	require.NoError(t, err)
	require.Zero(t, next, "a woken snooze is not waiting")
}

func TestContractScheduledMessagesKeepTheEnginesRules(t *testing.T) {
	w := newContract(t)
	chat := w.chat("anna", fakenet.ChatSpec{})
	req := w.chat("stranger", fakenet.ChatSpec{Request: true})
	at := time.Now().Add(time.Hour).UnixMilli()
	schedule := func(chat, text string, at int64) (object, error) {
		payload, err := w.s.Schedule(chat, text, at)
		if err != nil {
			return nil, err
		}
		return decode[object](t, payload, nil), nil
	}
	list := func() []object {
		payload, err := w.s.ScheduledMessages()
		return decode[[]object](t, payload, err)
	}

	_, err := schedule(chat, "  ", at)
	require.Error(t, err, "empty")
	_, err = schedule(chat, "x", time.Now().Add(-time.Minute).UnixMilli())
	require.Error(t, err, "past")
	_, err = schedule("!nothing:local", "x", at)
	require.Error(t, err, "unknown chat")
	_, err = schedule(req, "x", at)
	require.Error(t, err, "a request")
	require.Empty(t, list())

	later, err := schedule(chat, "later", at+5000)
	require.NoError(t, err)
	sooner, err := schedule(chat, "sooner", at)
	require.NoError(t, err)
	for _, key := range []string{"id", "network", "chatID", "body", "sendAtMS", "state", "detail"} {
		require.Contains(t, later, key)
	}
	require.Equal(t, "scheduled", later["state"])
	require.Equal(t, chat, later["chatID"])
	require.Equal(t, []string{"sooner", "later"}, bodies(list()), "soonest first")
	next, err := w.s.NextDueMS()
	require.NoError(t, err)
	require.EqualValues(t, at, next)

	events := w.count("scheduled")
	require.NoError(t, w.s.EditScheduled(later["id"].(string), "edited"))
	require.Error(t, w.s.EditScheduled(later["id"].(string), " "))
	require.Error(t, w.s.EditScheduled("nope", "x"))
	require.NoError(t, w.s.MoveScheduled(later["id"].(string), at-1000))
	require.Error(t, w.s.MoveScheduled(later["id"].(string), time.Now().Add(-time.Minute).UnixMilli()))
	require.Error(t, w.s.MoveScheduled("nope", at))
	require.Equal(t, []string{"edited", "sooner"}, bodies(list()))
	require.Greater(t, w.count("scheduled"), events)

	require.NoError(t, w.s.CancelScheduled(sooner["id"].(string)))
	require.Error(t, w.s.CancelScheduled(sooner["id"].(string)))
	require.Equal(t, []string{"edited"}, bodies(list()))

	// Sending now puts the message in the chat, once, and the scheduled one is gone.
	id, err := w.s.SendScheduledNow(later["id"].(string))
	require.NoError(t, err)
	require.Empty(t, list())
	msgs := w.page(chat, 0, "")
	require.Equal(t, id, msgs[len(msgs)-1]["id"])
	require.Equal(t, "edited", msgs[len(msgs)-1]["body"])
	_, err = w.s.SendScheduledNow(later["id"].(string))
	require.Error(t, err)
	require.Equal(t, []string{"edited"}, w.net.Sent())
}

func TestContractRunDueSendsWhatIsDueAndOnlyThat(t *testing.T) {
	w := newContract(t)
	chat := w.chat("anna", fakenet.ChatSpec{})
	soon := time.Now().Add(300 * time.Millisecond).UnixMilli()
	_, err := w.s.Schedule(chat, "due", soon)
	require.NoError(t, err)
	_, err = w.s.Schedule(chat, "not yet", time.Now().Add(time.Hour).UnixMilli())
	require.NoError(t, err)
	require.NoError(t, w.s.RunDue())
	require.Empty(t, w.net.Sent())
	time.Sleep(450 * time.Millisecond)
	require.NoError(t, w.s.RunDue())
	require.NoError(t, w.s.RunDue(), "again sends nothing more")
	require.Equal(t, []string{"due"}, w.net.Sent())
	payload, err := w.s.ScheduledMessages()
	require.Equal(t, []string{"not yet"}, bodies(decode[[]object](t, payload, err)))
	require.Equal(t, "due", w.page(chat, 0, "")[0]["body"])
}

const (
	contractResume = "I checked the account"
	contractLogOut = "log out and delete the chats here"
)

func (w *contractWorld) loggedOut() int {
	n := 0
	for _, p := range w.events.all() {
		if e := decode[object](w.t, p, nil); e["type"] == "state" && e["status"] == "logged-out" {
			n++
		}
	}
	return n
}

// stop brings a warning about the login, as the network does.
func (w *contractWorld) stop() {
	w.t.Helper()
	w.net.SetState(status.BridgeState{StateEvent: status.StateBadCredentials, Error: "meta-not-logged-in"})
	require.Eventually(w.t, func() bool { return w.s.Halted() != "" }, 5*time.Second, 10*time.Millisecond)
}

// openStopped is an engine without a login, stopped for the code if one is given.
func openStopped(t *testing.T, code string) *contractWorld {
	t.Helper()
	dir, net, events := t.TempDir(), fakenet.New(), &listener{}
	if code != "" {
		require.NoError(t, os.WriteFile(filepath.Join(dir, "halted"), []byte(code), 0o600))
	}
	s, err := open(dir, make([]byte, 32), make([]byte, 32), events, net)
	require.NoError(t, err)
	t.Cleanup(s.Close)
	<-s.engine.Started()
	require.Equal(t, code, s.Halted())
	return &contractWorld{t: t, s: s, net: net, events: events, ids: map[string]string{}}
}

func (w *contractWorld) pinned() []string {
	w.t.Helper()
	payload, err := w.s.OrganiseState()
	var out []string
	for _, p := range decode[object](w.t, payload, err)["pinned"].([]any) {
		out = append(out, p.(object)["network"].(string)+"/"+p.(object)["chatID"].(string))
	}
	return out
}

func TestContractLogOutNeedsItsConfirmationAndSaysSoOnce(t *testing.T) {
	w := openStopped(t, "")
	_, err := w.s.LogOut("yes")
	require.Error(t, err)
	require.Zero(t, w.loggedOut())

	ended, err := w.s.LogOut(contractLogOut)
	require.NoError(t, err)
	require.False(t, ended, "there was no session to end")
	require.Equal(t, 1, w.loggedOut())
	in, err := w.s.LoggedIn()
	require.NoError(t, err)
	require.False(t, in)

	suspended := openStopped(t, "suspended")
	ended, err = suspended.s.LogOut(contractLogOut)
	require.NoError(t, err)
	require.False(t, ended)
	require.Empty(t, suspended.s.Halted(), "a log out ends the stop")
}

func TestContractResumeNeedsItsConfirmationAndEndsTheStop(t *testing.T) {
	w := openStopped(t, "checkpoint")
	require.Error(t, w.s.Resume("yes"))
	require.Equal(t, "checkpoint", w.s.Halted())
	require.NoError(t, w.s.Resume(contractResume))
	require.Empty(t, w.s.Halted())

	<-w.s.engine.Started()
	states := w.count("state")
	require.Error(t, w.s.Resume("yes"), "also when not stopped")
	require.NoError(t, w.s.Resume(contractResume))
	require.Equal(t, states, w.count("state"), "nothing changed, nothing said")
}

func TestContractLogInAgainOnlyEndsAStopThatALoginCanEnd(t *testing.T) {
	suspended := openStopped(t, "suspended")
	_, err := suspended.s.LogInAgain("yes", "messenger")
	require.Error(t, err)
	_, err = suspended.s.LogInAgain(contractResume, "messenger")
	require.Error(t, err)
	require.Equal(t, "suspended", suspended.s.Halted())

	for _, code := range []string{"logged-out", ""} {
		w := openStopped(t, code)
		_, err = w.s.LogInAgain("yes", "messenger")
		require.Error(t, err, code)
		payload, err := w.s.LogInAgain(contractResume, "messenger")
		require.Equal(t, "cookies", decode[object](t, payload, err)["type"], code)
		require.Equal(t, code, w.s.Halted(), "stopped until the login is accepted")
	}
}

func TestContractLogOutAfterAStopAsksTheNetworkNothing(t *testing.T) {
	w := newContract(t)
	w.chat("anna", fakenet.ChatSpec{})
	w.stop()
	ended, err := w.s.LogOut(contractLogOut)
	require.NoError(t, err)
	require.False(t, ended)
	require.Empty(t, w.s.Halted())
	require.Equal(t, 1, w.loggedOut())
}

func TestContractLogOutTakesTheChatsAndWhatWasOrganisedForThem(t *testing.T) {
	w := newContract(t)
	chat := w.chat("anna", fakenet.ChatSpec{})
	w.say("anna", "a", "hello", 1_000, false)
	require.NoError(t, w.s.Pin("messenger", chat, true))
	require.NoError(t, w.s.Pin("telegram", "t1", true))
	require.NoError(t, w.s.Snooze("messenger", chat, time.Now().Add(time.Hour).UnixMilli()))
	_, err := w.s.Schedule(chat, "later", time.Now().Add(time.Hour).UnixMilli())
	require.NoError(t, err)

	_, err = w.s.LogOut("yes")
	require.Error(t, err)
	require.Len(t, w.all(chat), 1)
	require.Len(t, w.pinned(), 2)

	ended, err := w.s.LogOut(contractLogOut)
	require.NoError(t, err)
	require.True(t, ended)
	chats, err := w.s.Chats()
	require.NoError(t, err)
	require.Equal(t, "[]", chats)
	require.Equal(t, []string{"telegram/t1"}, w.pinned())
	payload, err := w.s.OrganiseState()
	require.Empty(t, decode[object](t, payload, err)["snoozed"])
	scheduled, err := w.s.ScheduledMessages()
	require.NoError(t, err)
	require.Equal(t, "[]", scheduled)
}

func TestContractLogInAgainRefusesARunningLogin(t *testing.T) {
	w := newContract(t)
	w.chat("anna", fakenet.ChatSpec{})
	_, err := w.s.LogInAgain(contractResume, "messenger")
	require.Error(t, err)
}
