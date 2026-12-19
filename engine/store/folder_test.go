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

func chatMembers(t *testing.T, s *Store) []FolderChatMember {
	t.Helper()
	out, err := s.FolderChatMembers(ctx)
	require.NoError(t, err)
	return out
}

func groupChat(t *testing.T, s *Store, c ChatRef) {
	t.Helper()
	_, err := s.LinkChat(ctx, c.Network, c.ChatID, true)
	require.NoError(t, err)
}

func TestAGroupJoinsAFolderByItsChatAndLeaves(t *testing.T) {
	s := open(t)
	groupChat(t, s, team)
	f := newFolder(t, s, "Family")
	require.NoError(t, s.AddChatToFolder(ctx, f, team))
	require.NoError(t, s.AddChatToFolder(ctx, f, team), "twice is fine")
	require.Equal(t, []FolderChatMember{{FolderID: f, Chat: team}}, chatMembers(t, s))
	require.Empty(t, members(t, s), "a group is not a person")
	require.NoError(t, s.RemoveChatFromFolder(ctx, f, team))
	require.Empty(t, chatMembers(t, s))
	require.NoError(t, s.RemoveChatFromFolder(ctx, f, team), "leaving twice is fine")
	require.ErrorIs(t, s.AddChatToFolder(ctx, 999, team), ErrNoFolder)
	require.ErrorIs(t, s.RemoveChatFromFolder(ctx, 999, team), ErrNoFolder)
}

func TestLeavingARuleFolderWithAGroupIsAnExclusion(t *testing.T) {
	s := open(t)
	groupChat(t, s, team)
	f := newFolder(t, s, "Groups", FolderRules{GroupsOnly: true})
	require.NoError(t, s.RemoveChatFromFolder(ctx, f, team))
	require.Equal(t, []FolderChatMember{{FolderID: f, Chat: team, Excluded: true}}, chatMembers(t, s))
	require.NoError(t, s.AddChatToFolder(ctx, f, team))
	require.Equal(t, []FolderChatMember{{FolderID: f, Chat: team}}, chatMembers(t, s))
	require.NoError(t, s.RemoveChatFromFolder(ctx, f, team))
	require.True(t, chatMembers(t, s)[0].Excluded)
}

func TestAChatThatHasAPersonJoinsAsThePerson(t *testing.T) {
	s := open(t)
	p := linked(t, s, anna, annaWA)
	f := newFolder(t, s, "F")
	require.NoError(t, s.AddChatToFolder(ctx, f, annaWA))
	require.Equal(t, []FolderMember{{f, p, false}}, members(t, s))
	require.Empty(t, chatMembers(t, s))
	require.NoError(t, s.RemoveChatFromFolder(ctx, f, anna))
	require.Empty(t, members(t, s))
}

func TestAChatThatGetsAPersonLaterBringsItsFoldersToThePerson(t *testing.T) {
	s := open(t)
	f, g := newFolder(t, s, "F"), newFolder(t, s, "G", FolderRules{UnreadOnly: true})
	require.NoError(t, s.AddChatToFolder(ctx, f, anna))
	require.NoError(t, s.RemoveChatFromFolder(ctx, g, anna))
	p, err := s.LinkChat(ctx, anna.Network, anna.ChatID, false)
	require.NoError(t, err)
	require.Empty(t, chatMembers(t, s), "the chat's own rows moved to the person")
	require.Equal(t, []FolderMember{{f, p, false}, {g, p, true}}, members(t, s))

	// A person that is in a folder already keeps what it has; in by hand on either side wins.
	require.NoError(t, s.AddChatToFolder(ctx, g, annaWA))
	q, err := s.LinkChat(ctx, annaWA.Network, annaWA.ChatID, false)
	require.NoError(t, err)
	require.Equal(t, []FolderMember{{g, q, false}}, func() (out []FolderMember) {
		for _, m := range members(t, s) {
			if m.PersonID == q {
				out = append(out, m)
			}
		}
		return
	}())
}

func TestAChatThatLeavesItsPersonOrBecomesAGroupTakesTheFoldersAsItsOwn(t *testing.T) {
	s := open(t)
	p := linked(t, s, anna, annaWA)
	f := newFolder(t, s, "F")
	require.NoError(t, s.AddToFolder(ctx, f, p))
	require.NoError(t, s.UnlinkChat(ctx, annaWA.Network, annaWA.ChatID))
	require.Equal(t, []FolderChatMember{{FolderID: f, Chat: annaWA}}, chatMembers(t, s))
	require.Equal(t, []FolderMember{{f, p, false}}, members(t, s))
	_, err := s.LinkChat(ctx, anna.Network, anna.ChatID, true)
	require.NoError(t, err)
	require.Equal(t, []FolderChatMember{{f, anna, false}, {f, annaWA, false}}, chatMembers(t, s))
	require.Empty(t, members(t, s), "the person had no other chat: it is gone")
}

func TestDeletingAFolderOrAMessengerChatLeavesNoChatRows(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "g1", Name: "Team", IsGroup: true}))
	g1 := ChatRef{NetworkMessenger, "g1"}
	f, h := newFolder(t, s, "F"), newFolder(t, s, "H")
	require.NoError(t, s.AddChatToFolder(ctx, f, g1))
	require.NoError(t, s.AddChatToFolder(ctx, h, g1))
	require.NoError(t, s.DeleteFolder(ctx, f))
	require.Equal(t, []FolderChatMember{{h, g1, false}}, chatMembers(t, s))
	_, err := s.DeleteChat(ctx, "g1")
	require.NoError(t, err)
	require.Zero(t, rows(t, s, "um_folder_chat"))
}

func TestAFolderOfAMessengerGroupSurvivesAReopen(t *testing.T) {
	path := filepath.Join(t.TempDir(), "um.db")
	s := openAt(t, path)
	f := newFolder(t, s, "F")
	require.NoError(t, s.AddChatToFolder(ctx, f, team))
	require.NoError(t, s.DB().Close())
	s = openAt(t, path)
	require.Len(t, chatMembers(t, s), 1)
}

func TestNoFolderIsNamedAll(t *testing.T) {
	s := open(t)
	for _, name := range []string{"All", "all", "  ALL ", "aLl"} {
		_, err := s.CreateFolder(ctx, name, "", FolderRules{})
		require.ErrorIs(t, err, ErrFolderReserved, name)
	}
	f := newFolder(t, s, "Everyone")
	require.ErrorIs(t, s.RenameFolder(ctx, f, " All", ""), ErrFolderReserved)
	require.NoError(t, s.RenameFolder(ctx, f, "All of us", ""), "only the whole name is taken")
	_, err := s.CreateFolder(ctx, "Allies", "", FolderRules{})
	require.NoError(t, err)
	require.Equal(t, []string{"All of us", "Allies"}, names(folders(t, s)))
}

func TestTwoChatsMadeOnePersonKeepAByHandAddOverAnExclusion(t *testing.T) {
	s := open(t)
	g := newFolder(t, s, "G", FolderRules{UnreadOnly: true})
	h := newFolder(t, s, "H", FolderRules{UnreadOnly: true})
	require.NoError(t, s.RemoveChatFromFolder(ctx, g, anna))
	require.NoError(t, s.AddChatToFolder(ctx, g, annaWA))
	require.NoError(t, s.RemoveChatFromFolder(ctx, h, anna))
	require.NoError(t, s.RemoveChatFromFolder(ctx, h, annaWA))
	p, err := s.newPerson(ctx, anna, annaWA)
	require.NoError(t, err)
	require.Equal(t, []FolderMember{{g, p, false}, {h, p, true}}, members(t, s))
}

// The merge rule, both ways round: in by hand on either side wins; out on one side and no row on the
// other is out; out on both is out.
func TestMergingPeopleAppliesOneFolderRuleWhicheverIsKept(t *testing.T) {
	for _, keepFirst := range []bool{true, false} {
		s := open(t)
		a := newFolder(t, s, "A", FolderRules{UnreadOnly: true}) // one in by hand, one out
		b := newFolder(t, s, "B", FolderRules{UnreadOnly: true}) // both out
		c := newFolder(t, s, "C", FolderRules{UnreadOnly: true}) // one out, none on the other
		require.NoError(t, s.RemoveChatFromFolder(ctx, a, anna))
		require.NoError(t, s.AddChatToFolder(ctx, a, annaWA))
		require.NoError(t, s.RemoveChatFromFolder(ctx, b, anna))
		require.NoError(t, s.RemoveChatFromFolder(ctx, b, annaWA))
		require.NoError(t, s.RemoveChatFromFolder(ctx, c, anna))
		pa, err := s.newPerson(ctx, anna)
		require.NoError(t, err)
		pw, err := s.newPerson(ctx, annaWA)
		require.NoError(t, err)
		keep, drop := pa, pw
		if !keepFirst {
			keep, drop = pw, pa
		}
		require.NoError(t, s.MergePersons(ctx, keep, drop))
		require.Equal(t, []FolderMember{{a, keep, false}, {b, keep, true}, {c, keep, true}}, members(t, s), "keepFirst=%v", keepFirst)
	}
}
