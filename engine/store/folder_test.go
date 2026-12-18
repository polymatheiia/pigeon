package store

import (
	"path/filepath"
	"testing"

	"github.com/stretchr/testify/require"
)

func folders(t *testing.T, s *Store) []Folder {
	t.Helper()
	out, err := s.Folders(ctx)
	require.NoError(t, err)
	return out
}

func names(fs []Folder) (out []string) {
	for _, f := range fs {
		out = append(out, f.Name)
	}
	return
}

func newFolder(t *testing.T, s *Store, name string, rules ...FolderRules) int64 {
	t.Helper()
	var r FolderRules
	if len(rules) > 0 {
		r = rules[0]
	}
	id, err := s.CreateFolder(ctx, name, "star", r)
	require.NoError(t, err)
	return id
}

func members(t *testing.T, s *Store) []FolderMember {
	t.Helper()
	out, err := s.FolderMembers(ctx)
	require.NoError(t, err)
	return out
}

func TestFoldersComeInTheOrderTheyWereMadeAndCanBeRenamed(t *testing.T) {
	s := open(t)
	require.Empty(t, folders(t, s))
	work := newFolder(t, s, "Work")
	newFolder(t, s, "Family")
	require.Equal(t, []string{"Work", "Family"}, names(folders(t, s)))
	require.Equal(t, "star", folders(t, s)[0].Icon)

	require.NoError(t, s.RenameFolder(ctx, work, "Office", "briefcase"))
	got := folders(t, s)
	require.Equal(t, "Office", got[0].Name)
	require.Equal(t, "briefcase", got[0].Icon)
	require.Equal(t, work, got[0].ID)
}

func TestAFolderNeedsAFreeName(t *testing.T) {
	s := open(t)
	work := newFolder(t, s, "Work")
	family := newFolder(t, s, "Family")
	_, err := s.CreateFolder(ctx, "  ", "", FolderRules{})
	require.ErrorIs(t, err, ErrFolderName)
	_, err = s.CreateFolder(ctx, " work ", "", FolderRules{})
	require.ErrorIs(t, err, ErrFolderExists, "names are compared without case and spaces")
	require.ErrorIs(t, s.RenameFolder(ctx, family, "WORK", ""), ErrFolderExists)
	require.NoError(t, s.RenameFolder(ctx, work, "work", ""), "a folder may take its own name in another case")
	require.ErrorIs(t, s.RenameFolder(ctx, 999, "x", ""), ErrNoFolder)
	require.Len(t, folders(t, s), 2)
}

func TestMovingAFolderSwapsItWithItsNeighbour(t *testing.T) {
	s := open(t)
	a, b, c := newFolder(t, s, "A"), newFolder(t, s, "B"), newFolder(t, s, "C")
	require.NoError(t, s.MoveFolder(ctx, c, -1))
	require.Equal(t, []string{"A", "C", "B"}, names(folders(t, s)))
	require.NoError(t, s.MoveFolder(ctx, a, 1))
	require.Equal(t, []string{"C", "A", "B"}, names(folders(t, s)))
	require.NoError(t, s.MoveFolder(ctx, c, -1), "the first cannot go up: nothing changes")
	require.NoError(t, s.MoveFolder(ctx, b, 1), "nor the last go down")
	require.Equal(t, []string{"C", "A", "B"}, names(folders(t, s)))
	require.ErrorIs(t, s.MoveFolder(ctx, 999, 1), ErrNoFolder)
	for i, f := range folders(t, s) {
		require.Equal(t, i, f.Position, "positions stay 0, 1, 2")
	}
}

func TestDeletingAFolderKeepsTheOrderOfTheRest(t *testing.T) {
	s := open(t)
	newFolder(t, s, "A")
	b := newFolder(t, s, "B")
	newFolder(t, s, "C")
	require.NoError(t, s.DeleteFolder(ctx, b))
	got := folders(t, s)
	require.Equal(t, []string{"A", "C"}, names(got))
	require.Equal(t, []int{0, 1}, []int{got[0].Position, got[1].Position})
	d := newFolder(t, s, "D")
	require.Equal(t, 2, folders(t, s)[2].Position)
	require.NotEqual(t, b, d, "an ID is not used again")
	require.ErrorIs(t, s.DeleteFolder(ctx, b), ErrNoFolder)
}

func TestAPersonJoinsAFolderOnceAndLeavesIt(t *testing.T) {
	s := open(t)
	p := linked(t, s, anna)
	f := newFolder(t, s, "Family")
	require.NoError(t, s.AddToFolder(ctx, f, p))
	require.NoError(t, s.AddToFolder(ctx, f, p), "twice is fine")
	require.Equal(t, []FolderMember{{FolderID: f, PersonID: p}}, members(t, s))
	require.NoError(t, s.RemoveFromFolder(ctx, f, p))
	require.Empty(t, members(t, s), "in a folder with no rules, leaving deletes the row")
	require.NoError(t, s.RemoveFromFolder(ctx, f, p), "leaving twice is fine")
}

func TestAddingNeedsAFolderAndAPerson(t *testing.T) {
	s := open(t)
	p := linked(t, s, anna)
	f := newFolder(t, s, "Family")
	require.ErrorIs(t, s.AddToFolder(ctx, 999, p), ErrNoFolder)
	require.ErrorIs(t, s.AddToFolder(ctx, f, 999), ErrNoPerson)
	require.ErrorIs(t, s.AddToFolder(ctx, f, 0), ErrNoPerson)
	require.Empty(t, members(t, s))
}

func TestLeavingAFolderWithRulesIsAnExclusionAndAddingBringsThemBack(t *testing.T) {
	s := open(t)
	p := linked(t, s, anna)
	f := newFolder(t, s, "Groups and Telegram", FolderRules{Networks: []string{"telegram"}})
	require.NoError(t, s.RemoveFromFolder(ctx, f, p))
	require.Equal(t, []FolderMember{{FolderID: f, PersonID: p, Excluded: true}}, members(t, s))
	require.NoError(t, s.AddToFolder(ctx, f, p), "an add by hand wins over the exclusion")
	require.Equal(t, []FolderMember{{FolderID: f, PersonID: p}}, members(t, s))
	require.NoError(t, s.RemoveFromFolder(ctx, f, p))
	require.True(t, members(t, s)[0].Excluded, "and leaving again excludes again")
}

func TestAFolderSavesItsRules(t *testing.T) {
	s := open(t)
	f := newFolder(t, s, "R")
	rules := FolderRules{Networks: []string{"telegram", "whatsapp"}, GroupsOnly: true, UnreadOnly: true, Requests: true, ExcludeMuted: true}
	require.NoError(t, s.SetFolderRules(ctx, f, rules))
	require.Equal(t, rules, folders(t, s)[0].Rules)
	require.NoError(t, s.SetFolderRules(ctx, f, FolderRules{}))
	require.Equal(t, FolderRules{}, folders(t, s)[0].Rules)
	require.ErrorIs(t, s.SetFolderRules(ctx, 999, rules), ErrNoFolder)
}

func TestDeletingAFolderOrAPersonRemovesTheirRows(t *testing.T) {
	s := open(t)
	p := linked(t, s, anna)
	q := linked(t, s, team2)
	f := newFolder(t, s, "A")
	g := newFolder(t, s, "B")
	for _, f := range []int64{f, g} {
		require.NoError(t, s.AddToFolder(ctx, f, p))
		require.NoError(t, s.AddToFolder(ctx, f, q))
	}
	require.Len(t, members(t, s), 4)
	require.NoError(t, s.DeleteFolder(ctx, f))
	require.Len(t, members(t, s), 2, "the folder's rows go with it")
	require.NoError(t, s.UnlinkChat(ctx, team2.Network, team2.ChatID))
	require.Equal(t, []FolderMember{{FolderID: g, PersonID: p}}, members(t, s), "a person with no chat left is in no folder")
	require.Equal(t, 1, rows(t, s, "um_person_chat"))
}

var team2 = ChatRef{"telegram", "t9"}

func TestMergingTwoPeopleKeepsTheFoldersOfBoth(t *testing.T) {
	s := open(t)
	a, err := s.LinkChat(ctx, anna.Network, anna.ChatID, false)
	require.NoError(t, err)
	b, err := s.LinkChat(ctx, annaWA.Network, annaWA.ChatID, false)
	require.NoError(t, err)
	f, g, h := newFolder(t, s, "F"), newFolder(t, s, "G"), newFolder(t, s, "H", FolderRules{UnreadOnly: true})
	require.NoError(t, s.AddToFolder(ctx, f, a))
	require.NoError(t, s.AddToFolder(ctx, g, b))
	require.NoError(t, s.AddToFolder(ctx, f, b))
	// In H one was left out and one added by hand: the add wins.
	require.NoError(t, s.RemoveFromFolder(ctx, h, a))
	require.NoError(t, s.AddToFolder(ctx, h, b))
	require.NoError(t, s.MergePersons(ctx, a, b))
	require.Equal(t, []FolderMember{{f, a, false}, {g, a, false}, {h, a, false}}, members(t, s))

	// Excluded on both sides stays excluded.
	c, err := s.LinkChat(ctx, team2.Network, team2.ChatID, false)
	require.NoError(t, err)
	require.NoError(t, s.RemoveFromFolder(ctx, h, a))
	require.NoError(t, s.RemoveFromFolder(ctx, h, c))
	require.NoError(t, s.MergePersons(ctx, a, c))
	var excluded []bool
	for _, m := range members(t, s) {
		if m.FolderID == h {
			excluded = append(excluded, m.Excluded)
		}
	}
	require.Equal(t, []bool{true}, excluded)
}

func TestASplitChatStaysInTheFoldersOfItsPerson(t *testing.T) {
	s := open(t)
	p := linked(t, s, anna, annaWA)
	f := newFolder(t, s, "Family")
	require.NoError(t, s.AddToFolder(ctx, f, p))
	q, err := s.SplitChat(ctx, annaWA.Network, annaWA.ChatID)
	require.NoError(t, err)
	require.NotEqual(t, p, q)
	require.Equal(t, []FolderMember{{f, p, false}, {f, q, false}}, members(t, s))
}

func TestLinkingTwoChatsKeepsTheFolderOnceWhenBothWereIn(t *testing.T) {
	s := open(t)
	a, err := s.LinkChat(ctx, anna.Network, anna.ChatID, false)
	require.NoError(t, err)
	b, err := s.LinkChat(ctx, annaWA.Network, annaWA.ChatID, false)
	require.NoError(t, err)
	f := newFolder(t, s, "F")
	require.NoError(t, s.AddToFolder(ctx, f, a))
	require.NoError(t, s.AddToFolder(ctx, f, b))
	require.NoError(t, s.MergePersons(ctx, a, b))
	require.Equal(t, []FolderMember{{f, a, false}}, members(t, s))
}

func TestFoldersSurviveAReopen(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	s := openAt(t, path)
	p := linked(t, s, anna)
	f := newFolder(t, s, "Family", FolderRules{GroupsOnly: true})
	require.NoError(t, s.AddToFolder(ctx, f, p))
	require.NoError(t, s.DB().Close())
	s = openAt(t, path)
	require.Equal(t, []string{"Family"}, names(folders(t, s)))
	require.True(t, folders(t, s)[0].Rules.GroupsOnly)
	require.Len(t, members(t, s), 1)
}

func TestUpgradingFromVersion14GivesTheSchemaOfANewStoreAndKeepsTheData(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	db := openOld(t, path, "testdata/v14")
	_, err := db.Exec(ctx, `INSERT INTO um_person (id) VALUES (4); INSERT INTO um_person_chat VALUES ('telegram', 't1', 4); INSERT INTO um_pin_person VALUES (4)`)
	require.NoError(t, err)
	require.NoError(t, db.Close())
	s := openAt(t, path)
	require.Equal(t, schema(t, open(t)), schema(t, s))
	require.Empty(t, folders(t, s), "no folders yet")
	require.Equal(t, []int64{4}, func() []int64 { o, _ := s.OrganiseByPerson(ctx); return o.PinnedPeople }())
	require.NoError(t, s.AddToFolder(ctx, newFolder(t, s, "F"), 4))
}
