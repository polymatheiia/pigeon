package store

import (
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"
)

func hits(t *testing.T, s *Store, query string) []SearchHit {
	t.Helper()
	got, err := s.Search(ctx, query, 50)
	require.NoError(t, err)
	return got
}

func messageHits(t *testing.T, s *Store, query string) (ids []string) {
	t.Helper()
	for _, h := range hits(t, s, query) {
		if h.Kind == "message" {
			ids = append(ids, h.MessageID)
		}
	}
	return
}

func TestFold(t *testing.T) {
	for in, want := range map[string]string{
		"Żółw!": "zolw", "Crème  brûlée": "creme brulee", "Straße": "strasse", "a.b-c": "a b c", "  ": "", "Ørsted": "orsted",
	} {
		require.Equal(t, want, Fold(in), in)
	}
}

func TestSearchFindsAccentedTextByPlainLetters(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "Mój żółw śpi", TimestampMS: 100})
	require.Equal(t, []string{"m1"}, messageHits(t, s, "zolw"))
	require.Equal(t, []string{"m1"}, messageHits(t, s, "ŻÓŁW"))
}

func TestSearchMatchesWordBeginningsOnly(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "meeting at six", TimestampMS: 100})
	require.Equal(t, []string{"m1"}, messageHits(t, s, "mee"))
	require.Empty(t, messageHits(t, s, "eting"))
	require.Equal(t, []string{"m1"}, messageHits(t, s, "six meet"), "every term must match")
	require.Empty(t, messageHits(t, s, "six seven"))
	require.Empty(t, hits(t, s, "   "))
	require.Empty(t, hits(t, s, "%"), "wildcards are not special")
}

func TestSearchIsNewestFirstAndLimited(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "old", ChatID: "c1", Body: "cat", TimestampMS: 100})
	insert(t, s, Message{ID: "new", ChatID: "c2", Body: "cat", TimestampMS: 300})
	insert(t, s, Message{ID: "mid", ChatID: "c1", Body: "cat", TimestampMS: 200})
	require.Equal(t, []string{"new", "mid", "old"}, messageHits(t, s, "cat"))
	got, err := s.Search(ctx, "cat", 2)
	require.NoError(t, err)
	require.Len(t, got, 2)
	require.Equal(t, "new", got[0].MessageID)
}

func TestSearchFindsPeopleAndGroupsByName(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "Zofia Żółtek", LastActivityMS: 50}))
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "g1", Name: "Zoo trip", IsGroup: true, LastActivityMS: 90}))
	got := hits(t, s, "zo")
	require.Len(t, got, 2)
	require.Equal(t, "g1", got[0].ChatID)
	require.Equal(t, "chat", got[0].Kind)
	require.True(t, got[0].IsGroup)
	require.Equal(t, "Zoo trip", got[0].ChatName)
	require.Equal(t, "c1", got[1].ChatID)
	require.Equal(t, "Zofia Żółtek", got[1].ChatName)
	require.Len(t, hits(t, s, "zolt"), 1)
}

func TestSearchHitNamesTheChat(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "c1", Name: "Bob", Network: "facebook", LastActivityMS: 1}))
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "hello there", TimestampMS: 100, FromMe: true})
	got := hits(t, s, "there")
	require.Len(t, got, 1)
	require.Equal(t, SearchHit{Kind: "message", ChatID: "c1", ChatName: "Bob", MessageID: "m1", Text: "hello there", TimestampMS: 100, FromMe: true}, got[0])
}

func TestSearchFindsCaptionsAndFileNames(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "", TimestampMS: 100,
		Media: &Media{Kind: "file", Name: "Faktura_Żabka.pdf", MIME: "application/pdf", Size: 1}})
	insert(t, s, Message{ID: "m2", ChatID: "c1", Body: "sunset at the lake", TimestampMS: 200,
		Media: &Media{Kind: "photo", Name: "IMG_0001.jpg", MIME: "image/jpeg", Size: 1}})
	require.Equal(t, []string{"m1"}, messageHits(t, s, "zabka"))
	require.Equal(t, []string{"m2"}, messageHits(t, s, "lake"))
	require.Equal(t, []string{"m2"}, messageHits(t, s, "img"))
	got := hits(t, s, "zabka")
	require.Equal(t, "Faktura_Żabka.pdf", got[0].Text, "a file's name stands in for an empty text")
}

func TestSearchLosesEditedAndUnsentText(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "secret plan", TimestampMS: 100})
	insert(t, s, Message{ID: "m2", ChatID: "c1", Body: "oops wrong", TimestampMS: 200})
	require.NoError(t, s.EditMessage(ctx, "m1", "public plan"))
	require.Empty(t, messageHits(t, s, "secret"))
	require.Equal(t, []string{"m1"}, messageHits(t, s, "public"))
	_, err := s.DeleteMessage(ctx, "m2")
	require.NoError(t, err)
	require.Empty(t, messageHits(t, s, "oops"))
	_, err = s.DeleteChat(ctx, "c1")
	require.NoError(t, err)
	require.Empty(t, hits(t, s, "plan"))
}

func TestSearchFollowsARedeliveredEditAndAReplacedSend(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "first draft", TimestampMS: 100})
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "final text", TimestampMS: 100})
	require.Empty(t, messageHits(t, s, "draft"))
	require.Equal(t, []string{"m1"}, messageHits(t, s, "final"))
	insert(t, s, Message{ID: "f1", ChatID: "c1", Body: "retry me", Status: "failed", TimestampMS: 300, FromMe: true})
	claimed, err := s.ReplaceFailed(ctx, "f1", "f2", 400)
	require.NoError(t, err)
	require.True(t, claimed)
	require.Equal(t, []string{"f2"}, messageHits(t, s, "retry"))
}

func TestSearchSkipsMessageRequests(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "r1", Name: "Stranger"}))
	insert(t, s, Message{ID: "m1", ChatID: "r1", Body: "buy my crypto", TimestampMS: 100})
	require.NoError(t, s.SetRequest(ctx, "r1", true))
	require.Empty(t, hits(t, s, "crypto"))
	require.Empty(t, hits(t, s, "stranger"))
	require.NoError(t, s.SetRequest(ctx, "r1", false))
	require.Len(t, hits(t, s, "crypto"), 1)
}

func TestUpgradeFromVersion3IndexesOldMessages(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	db := openOld(t, path, "testdata/v3")
	_, err := db.Exec(ctx, `
		INSERT INTO um_chat (id, name, preview, network, account_id, is_group, last_activity_ms)
		VALUES ('dm', 'Żaneta', 'hi', 'facebook', 'me', false, 100)`)
	require.NoError(t, err)
	_, err = db.Exec(ctx, `
		INSERT INTO um_message (id, chat_id, sender_id, sender_name, body, status, timestamp_ms, from_me)
		VALUES ('m1', 'dm', 'x', 'Żaneta', 'Żółty parasol', '', 100, false)`)
	require.NoError(t, err)
	_, err = db.Exec(ctx, `INSERT INTO um_media (message_id, kind, name, mime, size, path, used_ms)
		VALUES ('m1', 'photo', 'Zdjęcie.jpg', 'image/jpeg', 1, '', 100)`)
	require.NoError(t, err)
	require.NoError(t, db.Close())

	s := openAt(t, path)
	require.Equal(t, []string{"m1"}, messageHits(t, s, "zolty"))
	require.Equal(t, []string{"m1"}, messageHits(t, s, "zdjecie"))
	require.Len(t, hits(t, s, "zaneta"), 1, "the chat")
}

func TestSearchFollowsARenamedFile(t *testing.T) {
	s := open(t)
	m := Message{ID: "m1", ChatID: "c1", TimestampMS: 100, Media: &Media{Kind: "file", Name: "draft.pdf", MIME: "application/pdf", Size: 1}}
	insert(t, s, m)
	m.Media = &Media{Kind: "file", Name: "contract.pdf", MIME: "application/pdf", Size: 1}
	insert(t, s, m)
	require.Empty(t, messageHits(t, s, "draft"))
	require.Equal(t, []string{"m1"}, messageHits(t, s, "contract"))
}

func TestUpgradeFromVersion16IndexesWhatWasStored(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	db := openOld(t, path, "testdata/v16")
	_, err := db.Exec(ctx, `
		INSERT INTO um_chat (id, name, preview, network, account_id, is_group, last_activity_ms, folded_name)
		VALUES ('dm', 'Zed', 'hi', 'facebook', 'me', false, 100, 'zed');
		INSERT INTO um_message (id, chat_id, sender_id, sender_name, body, status, timestamp_ms, from_me, folded)
		VALUES ('m1', 'dm', 'x', 'Zed', 'Żółty parasol', '', 100, false, 'zolty parasol'),
		       ('m2', 'dm', 'x', 'Zed', '', '', 200, false, '');
		INSERT INTO um_media (message_id, kind, name, mime, size, path, used_ms, folded_name)
		VALUES ('m2', 'photo', 'Zdjęcie.jpg', 'image/jpeg', 1, '', 100, 'zdjecie jpg')`)
	require.NoError(t, err)
	require.NoError(t, db.Close())

	s := openAt(t, path)
	require.Equal(t, schema(t, open(t)), schema(t, s))
	require.Equal(t, []string{"m1"}, messageHits(t, s, "parasol"))
	require.Equal(t, []string{"m2"}, messageHits(t, s, "zdjec"))
	require.Equal(t, 2, count(t, s, "um_message_fts"))
}

func TestTheIndexFollowsEditsUnsendsAndDeletes(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "first draft", TimestampMS: 100})
	insert(t, s, Message{ID: "m2", ChatID: "c1", Body: "keep this", TimestampMS: 200})
	insert(t, s, Message{ID: "m3", ChatID: "c1", Body: "going away", TimestampMS: 300})
	require.NoError(t, s.EditMessageMarked(ctx, "m1", "second version"))
	require.Empty(t, messageHits(t, s, "draft"))
	require.Equal(t, []string{"m1"}, messageHits(t, s, "second"))
	_, _, err := s.MarkUnsent(ctx, "m2")
	require.NoError(t, err)
	require.Empty(t, messageHits(t, s, "keep"))
	_, err = s.DeleteMessage(ctx, "m3")
	require.NoError(t, err)
	require.Empty(t, messageHits(t, s, "going"))
	require.Equal(t, 2, count(t, s, "um_message_fts"), "one row for each message that is left")
}

func TestASearchWithNoLetterOrDigitReadsTheMessagesAndMatchesNothingSpecial(t *testing.T) {
	s := open(t)
	insert(t, s, Message{ID: "m1", ChatID: "c1", Body: "a \"quoted\" word", TimestampMS: 100})
	require.Equal(t, []string{"m1"}, messageHits(t, s, `"quo`), "quotes in a term do not break the query")
	require.Empty(t, messageHits(t, s, `"`))
	require.Empty(t, messageHits(t, s, "* OR 1"))
}
