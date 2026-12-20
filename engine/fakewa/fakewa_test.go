package fakewa

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"regexp"
	"testing"
	"time"

	"github.com/stretchr/testify/assert"
	"github.com/stretchr/testify/require"
	"go.mau.fi/mautrix-whatsapp/pkg/connector"
	"go.mau.fi/mautrix-whatsapp/pkg/waid"
	"maunium.net/go/mautrix/bridgev2"
	"maunium.net/go/mautrix/bridgev2/database"
	"maunium.net/go/mautrix/bridgev2/networkid"
	"maunium.net/go/mautrix/event"

	"unifiedmessenger/engine/core"
	"unifiedmessenger/engine/store"
)

var ctx = context.Background()

func open(t *testing.T, net *Network) *core.Engine {
	t.Helper()
	e, err := core.Open(ctx, core.Config{
		DataDir: t.TempDir(), Key: make([]byte, 32), Network: net,
		ConnectWindow: time.Millisecond, HistoryDelaySeconds: 1,
	})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	return e
}

func loggedIn(t *testing.T) (*core.Engine, *Network) {
	t.Helper()
	net := New()
	e := open(t, net)
	require.NoError(t, net.AddLogin(ctx))
	return e, net
}

// chats waits until n chats are stored and returns them.
func chats(t *testing.T, e *core.Engine, n int) []store.Chat {
	t.Helper()
	var list []store.Chat
	require.Eventually(t, func() bool {
		var err error
		list, err = e.Chats(ctx)
		return err == nil && len(list) == n
	}, 5*time.Second, 10*time.Millisecond)
	return list
}

func messages(t *testing.T, e *core.Engine, chatID string, n int) []store.Message {
	t.Helper()
	var list []store.Message
	require.Eventually(t, func() bool {
		var err error
		list, err = e.Messages(ctx, chatID, 0, "")
		return err == nil && len(list) == n
	}, 5*time.Second, 10*time.Millisecond)
	return list
}

func TestDeliverStoresAChat(t *testing.T) {
	e, net := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")

	list := chats(t, e, 1)
	got := messages(t, e, list[0].ID, 1)
	assert.Equal(t, "hi", got[0].Body)
	assert.False(t, got[0].FromMe)

	net.DeliverOwn("c1", "m2", "yo")
	got = messages(t, e, list[0].ID, 2)
	assert.True(t, got[1].FromMe || got[0].FromMe)
}

// Two accounts are two engines with a network each: nothing is shared.
func TestTwoNetworksTwoDirectories(t *testing.T) {
	e1, net1 := loggedIn(t)
	e2, net2 := loggedIn(t)
	net1.Deliver("c1", "m1", "bob", "hi")
	net2.Deliver("c1", "m1", "bob", "hi")
	c1, c2 := chats(t, e1, 1), chats(t, e2, 1)

	_, err := e1.Send(ctx, c1[0].ID, "from one")
	require.NoError(t, err)

	assert.Equal(t, []string{"from one"}, net1.Sent())
	assert.Empty(t, net2.Sent())
	assert.Equal(t, 1, net1.Attempts())
	assert.Zero(t, net2.Attempts())
	messages(t, e2, c2[0].ID, 1)
}

func TestSendFailuresAreScripted(t *testing.T) {
	e, net := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	chatID := chats(t, e, 1)[0].ID

	net.FailSends(true)
	id, err := e.Send(ctx, chatID, "lost")
	require.NoError(t, err)
	assert.Empty(t, net.Sent())
	failed := false
	for _, m := range messages(t, e, chatID, 2) {
		failed = failed || (m.ID == id && m.Status == "failed")
	}
	assert.True(t, failed)

	net.FailSends(false)
	release := net.HoldSends()
	done := make(chan struct{})
	go func() {
		defer close(done)
		_, err := e.Send(ctx, chatID, "later")
		assert.NoError(t, err)
	}()
	require.Eventually(t, func() bool { return net.Attempts() == 2 }, 5*time.Second, 10*time.Millisecond)
	assert.Equal(t, []string(nil), net.Sent())
	release()
	<-done
	assert.Equal(t, []string{"later"}, net.Sent())
}

func TestDeliverMediaCarriesTheReference(t *testing.T) {
	e, net := loggedIn(t)
	net.DeliverMedia("c1", "m1", "bob", Media{Kind: "photo", Name: "a.jpg", MIME: "image/jpeg", Size: 8, Ref: []byte("ref")})
	net.DeliverMedia("c1", "m2", "bob", Media{Kind: "voice", Name: "v.ogg", MIME: "audio/ogg; codecs=opus", Size: 3, Ref: []byte("ref2")})

	chatID := chats(t, e, 1)[0].ID
	got := messages(t, e, chatID, 2)
	byRef := map[string]*store.Media{}
	for _, m := range got {
		require.NotNil(t, m.Media)
		byRef[string(m.Media.Ref)] = m.Media
	}
	require.Contains(t, byRef, "ref")
	assert.Equal(t, "photo", byRef["ref"].Kind)
	assert.Equal(t, "a.jpg", byRef["ref"].Name)
	assert.Equal(t, "image/jpeg", byRef["ref"].MIME)
	assert.EqualValues(t, 8, byRef["ref"].Size)
	require.Contains(t, byRef, "ref2")
	assert.Equal(t, "voice", byRef["ref2"].Kind)
}

func TestDeliverDisappearingSetsATimer(t *testing.T) {
	e, net := loggedIn(t)
	net.DeliverDisappearing("c1", "m1", "bob", "gone soon", time.Hour)

	chatID := chats(t, e, 1)[0].ID
	messages(t, e, chatID, 1)
	br := net.bridge()
	require.Eventually(t, func() bool {
		upcoming, err := br.DB.DisappearingMessage.GetUpcoming(ctx, 24*time.Hour, 10)
		return err == nil && len(upcoming) == 1 && upcoming[0].Timer == time.Hour &&
			upcoming[0].Type == event.DisappearingTypeAfterSend
	}, 5*time.Second, 10*time.Millisecond)
}

func TestHistoryPages(t *testing.T) {
	e, net := loggedIn(t)
	net.AddChat("c1", ChatSpec{Direct: true})
	chatID := chats(t, e, 1)[0].ID
	net.HistoryPages("c1", []string{"old 1", "old 2"}, []string{"older 1"})

	atStart, err := e.LoadOlder(ctx, chatID)
	require.NoError(t, err)
	assert.False(t, atStart)
	messages(t, e, chatID, 2)
	assert.Equal(t, 1, net.FetchCount("c1"))

	atStart, err = e.LoadOlder(ctx, chatID)
	require.NoError(t, err)
	assert.False(t, atStart)
	messages(t, e, chatID, 3)
	assert.Equal(t, 2, net.FetchCount("c1"))

	// The second page was the last one.
	atStart, err = e.LoadOlder(ctx, chatID)
	require.NoError(t, err)
	assert.True(t, atStart)
	assert.Equal(t, 2, net.FetchCount("c1"))
}

func TestEndHistoryEndsTheNextPage(t *testing.T) {
	e, net := loggedIn(t)
	net.AddChat("c1", ChatSpec{Direct: true})
	chatID := chats(t, e, 1)[0].ID
	net.EndHistory("c1")

	_, err := e.LoadOlder(ctx, chatID)
	require.NoError(t, err)
	atStart, err := e.LoadOlder(ctx, chatID)
	require.NoError(t, err)
	assert.True(t, atStart)
	assert.Equal(t, 1, net.FetchCount("c1"))
}

func TestChatMuteAndKind(t *testing.T) {
	e, net := loggedIn(t)
	net.AddChat("c1", ChatSpec{Direct: true, MutedUntil: time.Now().Add(time.Hour)})
	net.AddChat("g1", ChatSpec{})
	list := chats(t, e, 2)
	muted := 0
	groups := 0
	for _, c := range list {
		if c.Muted {
			muted++
		}
		if c.IsGroup {
			groups++
		}
	}
	assert.Equal(t, 1, muted)
	assert.Equal(t, 1, groups)
}

// login returns the owner's login on the network.
func login(t *testing.T, net *Network) *bridgev2.UserLogin {
	t.Helper()
	user, err := net.bridge().GetUserByMXID(ctx, "@me:local")
	require.NoError(t, err)
	l := user.GetDefaultLogin()
	require.NotNil(t, l)
	return l
}

func TestPairingScript(t *testing.T) {
	net := New()
	e := open(t, net)
	user, err := net.bridge().GetUserByMXID(ctx, "@me:local")
	require.NoError(t, err)

	require.Len(t, net.GetLoginFlows(), 1)
	assert.Equal(t, "phone", net.GetLoginFlows()[0].ID)
	_, err = net.CreateLogin(ctx, user, "qr")
	require.Error(t, err)

	process, err := net.CreateLogin(ctx, user, "phone")
	require.NoError(t, err)
	input, ok := process.(bridgev2.LoginProcessUserInput)
	require.True(t, ok)
	waiting, ok := process.(bridgev2.LoginProcessDisplayAndWait)
	require.True(t, ok)

	step, err := process.Start(ctx)
	require.NoError(t, err)
	assert.Equal(t, bridgev2.LoginStepTypeUserInput, step.Type)
	assert.Equal(t, connector.LoginStepIDPhoneNumber, step.StepID)
	require.Len(t, step.UserInputParams.Fields, 1)
	assert.Equal(t, "phone_number", step.UserInputParams.Fields[0].ID)
	assert.Equal(t, bridgev2.LoginInputFieldTypePhoneNumber, step.UserInputParams.Fields[0].Type)
	assert.Zero(t, net.PairingRequests())

	step, err = input.SubmitUserInput(ctx, map[string]string{"phone_number": "+48 123 456 789"})
	require.NoError(t, err)
	assert.Equal(t, bridgev2.LoginStepTypeDisplayAndWait, step.Type)
	assert.Equal(t, connector.LoginStepIDCode, step.StepID)
	assert.Equal(t, bridgev2.LoginDisplayTypeCode, step.DisplayAndWaitParams.Type)
	assert.Regexp(t, regexp.MustCompile(`^[A-Z0-9]{4}-[A-Z0-9]{4}$`), step.DisplayAndWaitParams.Data)
	assert.Equal(t, []string{step.DisplayAndWaitParams.Data}, net.PairingCodes())
	assert.Equal(t, 1, net.PairingRequests())
	assert.Equal(t, []string{"+48 123 456 789"}, net.PairingPhones())

	in, err := e.LoggedIn(ctx)
	require.NoError(t, err)
	assert.False(t, in, "linking is not done until the code is entered")

	net.EnterCode()
	step, err = waiting.Wait(ctx)
	require.NoError(t, err)
	assert.Equal(t, bridgev2.LoginStepTypeComplete, step.Type)
	assert.Equal(t, connector.LoginStepIDComplete, step.StepID)
	assert.Equal(t, networkid.UserLoginID(loginID), step.CompleteParams.UserLoginID)
	assert.Equal(t, 1, net.Connects())

	in, err = e.LoggedIn(ctx)
	require.NoError(t, err)
	assert.True(t, in)
	assert.Equal(t, uint16(1), login(t, net).Metadata.(*waid.UserLoginMetadata).WADeviceID)
}

func TestWaitEndsWithTheCodeExpiring(t *testing.T) {
	net := New()
	open(t, net)
	user, err := net.bridge().GetUserByMXID(ctx, "@me:local")
	require.NoError(t, err)
	process, err := net.CreateLogin(ctx, user, "phone")
	require.NoError(t, err)
	_, err = process.Start(ctx)
	require.NoError(t, err)
	_, err = process.(bridgev2.LoginProcessUserInput).SubmitUserInput(ctx, map[string]string{"phone_number": "+48123456789"})
	require.NoError(t, err)

	got := make(chan error, 1)
	go func() {
		_, err := process.(bridgev2.LoginProcessDisplayAndWait).Wait(ctx)
		got <- err
	}()
	select {
	case err := <-got:
		t.Fatalf("Wait returned before the code expired: %v", err)
	case <-time.After(50 * time.Millisecond):
	}
	net.ExpireCode()
	assert.ErrorIs(t, <-got, connector.ErrLoginTimeout)
	assert.Zero(t, net.Connects())
}

func TestWaitEndsWithItsContext(t *testing.T) {
	net := New()
	open(t, net)
	user, err := net.bridge().GetUserByMXID(ctx, "@me:local")
	require.NoError(t, err)
	process, err := net.CreateLogin(ctx, user, "phone")
	require.NoError(t, err)
	waitCtx, cancel := context.WithTimeout(ctx, 50*time.Millisecond)
	defer cancel()
	_, err = process.(bridgev2.LoginProcessDisplayAndWait).Wait(waitCtx)
	assert.ErrorIs(t, err, context.DeadlineExceeded)
}

func TestPairingFailuresAreScripted(t *testing.T) {
	net := New()
	open(t, net)
	user, err := net.bridge().GetUserByMXID(ctx, "@me:local")
	require.NoError(t, err)
	process, err := net.CreateLogin(ctx, user, "phone")
	require.NoError(t, err)
	input := process.(bridgev2.LoginProcessUserInput)

	// Numbers are checked as whatsmeow checks them.
	_, err = input.SubmitUserInput(ctx, map[string]string{"phone_number": "+12345"})
	assert.ErrorIs(t, err, connector.ErrPhoneNumberTooShort)
	_, err = input.SubmitUserInput(ctx, map[string]string{"phone_number": "0123456789"})
	assert.ErrorIs(t, err, connector.ErrPhoneNumberIsNotInternational)
	assert.Empty(t, net.PairingCodes())

	boom := bridgev2.RespError{ErrCode: "FAKE.BOOM"}
	net.FailPairing(boom)
	_, err = input.SubmitUserInput(ctx, map[string]string{"phone_number": "+48123456789"})
	assert.ErrorIs(t, err, boom)
	assert.Equal(t, 3, net.PairingRequests())
	assert.Empty(t, net.PairingCodes())

	net.FailPairing(nil)
	release := net.HoldPairing()
	done := make(chan *bridgev2.LoginStep, 1)
	go func() {
		step, _ := input.SubmitUserInput(ctx, map[string]string{"phone_number": "+48123456789"})
		done <- step
	}()
	select {
	case <-done:
		t.Fatal("the request finished while held")
	case <-time.After(50 * time.Millisecond):
	}
	release()
	assert.NotNil(t, <-done)
	assert.Len(t, net.PairingCodes(), 1)
}

func TestCapabilitiesAreWhatsApps(t *testing.T) {
	e, net := loggedIn(t)
	net.Deliver("c1", "m1", "bob", "hi")
	chatID := chats(t, e, 1)[0].ID
	dir := t.TempDir()
	write := func(name string) string {
		path := filepath.Join(dir, name)
		require.NoError(t, os.WriteFile(path, []byte("data"), 0o600))
		return path
	}
	kindOf := func(id string) string {
		list, err := e.Messages(ctx, chatID, 0, "")
		require.NoError(t, err)
		for _, m := range list {
			if m.ID == id {
				require.NotNil(t, m.Media)
				return m.Media.Kind
			}
		}
		t.Fatalf("message %s is not stored", id)
		return ""
	}

	// Voice notes are Ogg Opus only; an MP4 recording goes as a plain file.
	id, err := e.SendFile(ctx, chatID, write("a.m4a"), "voice", "audio/mp4", "a.m4a", store.MediaInfo{})
	require.NoError(t, err)
	assert.Equal(t, "file", kindOf(id))
	id, err = e.SendFile(ctx, chatID, write("b.ogg"), "voice", "audio/ogg; codecs=opus", "b.ogg", store.MediaInfo{})
	require.NoError(t, err)
	assert.Equal(t, "voice", kindOf(id))

	files := net.Files()
	require.Len(t, files, 2)
	assert.True(t, files[1].Voice)
	assert.Equal(t, "audio/ogg; codecs=opus", files[1].MIME)
	assert.Equal(t, []byte("data"), files[1].Data)

	// Files go up to 2000 MB, and any type goes.
	features := login(t, net).Client.GetCapabilities(ctx, &bridgev2.Portal{Portal: &database.Portal{
		PortalKey: networkid.PortalKey{ID: "c1"}, RoomType: database.RoomTypeDM, Metadata: &waid.PortalMetadata{},
	}})
	assert.EqualValues(t, 2000*1024*1024, features.File[event.MsgFile].MaxSize)
	assert.False(t, features.File[event.MsgFile].GetMimeSupport("application/zip").Reject())
}

func TestContactsAndLookups(t *testing.T) {
	_, net := loggedIn(t)
	client := login(t, net).Client
	search := client.(bridgev2.UserSearchingNetworkAPI)
	resolve := client.(bridgev2.IdentifierResolvingNetworkAPI)
	contacts := client.(interface {
		IsAddressBookContact(context.Context, networkid.PortalID) (bool, error)
		OwnerWroteInHistory(context.Context, networkid.PortalID) (bool, error)
	})

	net.AddContact("48111", "Ann Lee")
	net.AddContact("48222", "Bob")
	found, err := search.SearchUsers(ctx, "ann")
	require.NoError(t, err)
	require.Len(t, found, 1)
	assert.Equal(t, networkid.UserID("48111"), found[0].UserID)
	assert.Equal(t, "Ann Lee", *found[0].UserInfo.Name)
	assert.Empty(t, net.LookupCalls(), "searching the address book asks nobody")

	is, err := contacts.IsAddressBookContact(ctx, "48111")
	require.NoError(t, err)
	assert.True(t, is)
	is, err = contacts.IsAddressBookContact(ctx, "48999")
	require.NoError(t, err)
	assert.False(t, is)
	net.AddContact("48111", "")
	is, err = contacts.IsAddressBookContact(ctx, "48111")
	require.NoError(t, err)
	assert.False(t, is, "an empty name removes the contact")

	wrote, err := contacts.OwnerWroteInHistory(ctx, "c1")
	require.NoError(t, err)
	assert.False(t, wrote)
	net.SetOwnerWrote("c1", true)
	wrote, err = contacts.OwnerWroteInHistory(ctx, "c1")
	require.NoError(t, err)
	assert.True(t, wrote)

	resp, err := resolve.ResolveIdentifier(ctx, "48333", true)
	require.NoError(t, err)
	assert.Equal(t, networkid.UserID("48333"), resp.UserID)
	require.NotNil(t, resp.Chat)
	assert.Equal(t, networkid.PortalID("48333"), resp.Chat.PortalKey.ID)
	assert.Equal(t, []string{"48333"}, net.LookupCalls())

	boom := bridgev2.RespError{ErrCode: "FAKE.BOOM"}
	net.ResolveFails(boom)
	_, err = resolve.ResolveIdentifier(ctx, "48444", false)
	assert.ErrorIs(t, err, boom)
	assert.Equal(t, []string{"48333", "48444"}, net.LookupCalls())
}

func TestGroupCreation(t *testing.T) {
	_, net := loggedIn(t)
	groups := login(t, net).Client.(bridgev2.GroupCreatingNetworkAPI)

	resp, err := groups.CreateGroup(ctx, &bridgev2.GroupCreateParams{
		Name:         &event.RoomNameEventContent{Name: "Team"},
		Participants: []networkid.UserID{"48111", "48222"},
	})
	require.NoError(t, err)
	assert.NotEmpty(t, resp.PortalKey.ID)
	assert.Equal(t, []string{"Team"}, net.GroupsCreated())
	assert.Equal(t, [][]string{{"48111", "48222"}}, net.GroupMembers())

	boom := bridgev2.RespError{ErrCode: "FAKE.BOOM"}
	net.FailGroupCreate(boom)
	_, err = groups.CreateGroup(ctx, &bridgev2.GroupCreateParams{Name: &event.RoomNameEventContent{Name: "Two"}})
	assert.ErrorIs(t, err, boom)
	assert.Equal(t, []string{"Team", "Two"}, net.GroupsCreated())
}

func TestAnIncomingCallShowsAsACallEntry(t *testing.T) {
	e, net := loggedIn(t)
	net.DeliverCall("c1", "call1", "bob", "video")
	net.DeliverCall("c2", "call2", "bob", "")

	byName := map[string]store.Message{}
	require.Eventually(t, func() bool {
		list, err := e.Chats(ctx)
		if err != nil || len(list) != 2 {
			return false
		}
		for _, c := range list {
			got, err := e.Messages(ctx, c.ID, 0, "")
			if err != nil || len(got) != 1 {
				return false
			}
			byName[c.Name] = got[0]
		}
		return true
	}, 5*time.Second, 10*time.Millisecond)
	for _, m := range byName {
		require.NotNil(t, m.Call)
		assert.True(t, m.Call.Incoming)
		assert.False(t, m.Call.Missed)
		assert.Contains(t, m.Body, "Use the WhatsApp app to answer")
	}
	videos := 0
	for _, m := range byName {
		if m.Call.Video {
			videos++
		}
	}
	assert.Equal(t, 1, videos)
}

// open with a profile that can reject a call, and records what it was asked.
func openRejecting(t *testing.T, net *Network, rejected *[]string, fail error) *core.Engine {
	t.Helper()
	e, err := core.Open(ctx, core.Config{
		DataDir: t.TempDir(), Key: make([]byte, 32), Network: net,
		ConnectWindow: time.Millisecond, HistoryDelaySeconds: 1,
		Profile: &core.Profile{RejectCall: func(_ context.Context, _ *bridgev2.UserLogin, id networkid.MessageID) error {
			if fail != nil {
				return fail
			}
			*rejected = append(*rejected, string(id))
			return nil
		}},
	})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	require.NoError(t, net.AddLogin(ctx))
	return e
}

func callMessage(t *testing.T, e *core.Engine, n int) store.Message {
	t.Helper()
	list := chats(t, e, n)
	for _, c := range list {
		if got, err := e.Messages(ctx, c.ID, 0, ""); err == nil && len(got) == 1 && got[0].Call != nil {
			return got[0]
		}
	}
	require.Eventually(t, func() bool {
		for _, c := range list {
			if got, err := e.Messages(ctx, c.ID, 0, ""); err == nil && len(got) == 1 && got[0].Call != nil {
				return true
			}
		}
		return false
	}, 5*time.Second, 10*time.Millisecond)
	return callMessage(t, e, n)
}

func TestDecliningARingingCallRejectsItOnceAndMarksTheLine(t *testing.T) {
	var rejected []string
	net := New()
	e := openRejecting(t, net, &rejected, nil)
	net.DeliverCall("c1", "call-1", "bob", "")
	m := callMessage(t, e, 1)
	require.True(t, m.Call.Incoming)

	require.NoError(t, e.DeclineCall(ctx, m.ID))
	assert.Equal(t, []string{"call-1"}, rejected)
	got := messages(t, e, m.ChatID, 1)[0]
	assert.True(t, got.Call.Declined)
	assert.False(t, got.Call.Incoming)

	// A second tap is refused and sends nothing.
	assert.ErrorIs(t, e.DeclineCall(ctx, m.ID), core.ErrNotRinging)
	assert.Equal(t, []string{"call-1"}, rejected)
}

func TestAnUnrejectedCallStaysRingingAndSaysWhy(t *testing.T) {
	var rejected []string
	net := New()
	e := openRejecting(t, net, &rejected, errors.New("not connected"))
	net.DeliverCall("c1", "call-1", "bob", "video")
	m := callMessage(t, e, 1)
	require.Error(t, e.DeclineCall(ctx, m.ID))
	got := messages(t, e, m.ChatID, 1)[0]
	assert.True(t, got.Call.Incoming)
	assert.False(t, got.Call.Declined)
}

func TestOnlyAnIncomingCallOfTheOwnersPersonCanBeDeclined(t *testing.T) {
	var rejected []string
	net := New()
	e := openRejecting(t, net, &rejected, nil)
	net.Deliver("c1", "m1", "bob", "hello")
	list := chats(t, e, 1)
	text := messages(t, e, list[0].ID, 1)[0]
	assert.ErrorIs(t, e.DeclineCall(ctx, text.ID), core.ErrNotRinging)
	assert.ErrorIs(t, e.DeclineCall(ctx, "$nothing"), core.ErrUnknownMessage)
	assert.Empty(t, rejected)
}

func TestACallThatRangLongAgoIsOverAndNothingIsSent(t *testing.T) {
	var rejected []string
	net := New()
	now := time.Now()
	e, err := core.Open(ctx, core.Config{
		DataDir: t.TempDir(), Key: make([]byte, 32), Network: net,
		ConnectWindow: time.Millisecond, HistoryDelaySeconds: 1,
		Now: func() time.Time { return now },
		Profile: &core.Profile{RejectCall: func(_ context.Context, _ *bridgev2.UserLogin, id networkid.MessageID) error {
			rejected = append(rejected, string(id))
			return nil
		}},
	})
	require.NoError(t, err)
	t.Cleanup(e.Close)
	<-e.Started()
	require.NoError(t, net.AddLogin(ctx))
	net.DeliverCall("c1", "call-1", "bob", "")
	m := callMessage(t, e, 1)
	now = now.Add(2 * time.Minute)
	assert.ErrorIs(t, e.DeclineCall(ctx, m.ID), core.ErrCallOver)
	assert.Empty(t, rejected)
}

func TestANetworkWithoutRejectingCannotDecline(t *testing.T) {
	net := New()
	e := open(t, net)
	require.NoError(t, net.AddLogin(ctx))
	net.DeliverCall("c1", "call-1", "bob", "")
	m := callMessage(t, e, 1)
	assert.ErrorIs(t, e.DeclineCall(ctx, m.ID), core.ErrNoDecline)
}

func TestTheCallLineSaysWhetherItCanBeDeclined(t *testing.T) {
	var rejected []string
	net := New()
	e := openRejecting(t, net, &rejected, nil)
	net.DeliverCall("c1", "call-1", "bob", "")
	m := callMessage(t, e, 1)
	require.NotNil(t, m.Actions)
	assert.True(t, m.Actions.Decline, "a ringing call can be declined")

	require.NoError(t, e.DeclineCall(ctx, m.ID))
	assert.False(t, messages(t, e, m.ChatID, 1)[0].Actions.Decline, "once declined it cannot be again")

	plain := New()
	other := open(t, plain)
	require.NoError(t, plain.AddLogin(ctx))
	plain.DeliverCall("c1", "call-1", "bob", "")
	assert.False(t, callMessage(t, other, 1).Actions.Decline, "a network that cannot reject offers nothing")
}
