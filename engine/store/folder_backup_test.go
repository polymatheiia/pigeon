package store

import (
	"testing"

	"github.com/stretchr/testify/require"
)

func exportedFolders(t *testing.T, s *Store) []FolderRow {
	t.Helper()
	app, err := s.ExportApp(ctx)
	require.NoError(t, err)
	return app.Folders
}

func TestExportWritesFoldersByChatNeverByPersonID(t *testing.T) {
	s := open(t)
	p := linked(t, s, anna, annaWA)
	q := linked(t, s, team2)
	work := newFolder(t, s, "Work", FolderRules{Networks: []string{"telegram"}, UnreadOnly: true})
	family := newFolder(t, s, "Family")
	newFolder(t, s, "Empty")
	require.NoError(t, s.AddToFolder(ctx, family, p))
	require.NoError(t, s.RemoveFromFolder(ctx, work, q))
	require.NoError(t, s.MoveFolder(ctx, family, -1))

	require.Equal(t, []FolderRow{
		{Name: "Family", Icon: "star", People: []FolderPersonRow{{Chats: []ChatRef{anna, annaWA}}}},
		{Name: "Work", Icon: "star", Rules: FolderRules{Networks: []string{"telegram"}, UnreadOnly: true},
			People: []FolderPersonRow{{Chats: []ChatRef{team2}, Excluded: true}}},
		{Name: "Empty", Icon: "star"},
	}, exportedFolders(t, s), "in the order of the tabs; a person is their chats")
}

func TestExportLeavesOutTheChatsABackupDoesNotKeep(t *testing.T) {
	s := open(t)
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "m1", Name: "Anna", Network: "messenger"}))
	require.NoError(t, s.UpsertChat(ctx, Chat{ID: "m2", Name: "Stranger", Network: "messenger"}))
	p := linked(t, s, annaMsg, ChatRef{NetworkMessenger, "m2"}, anna)
	require.NoError(t, s.SetRequest(ctx, "m2", true))
	require.NoError(t, s.AddToFolder(ctx, newFolder(t, s, "F"), p))
	require.Equal(t, []ChatRef{annaMsg, anna}, exportedFolders(t, s)[0].People[0].Chats, "a message request is not in the backup")
}

func importFolders(t *testing.T, s *Store, rows ...FolderRow) ImportResult {
	t.Helper()
	res, err := s.ImportApp(ctx, ImportApp{Folders: rows})
	require.NoError(t, err)
	return res
}

func TestImportAddsFoldersAndTheirPeopleByChat(t *testing.T) {
	s := open(t)
	// The people here have other IDs than where the backup was made.
	linked(t, s, ChatRef{"telegram", "other1"})
	linked(t, s, ChatRef{"telegram", "other2"})
	p := linked(t, s, anna, annaWA)
	q := linked(t, s, team2)
	res := importFolders(t, s,
		FolderRow{Name: "Family", Icon: "heart", People: []FolderPersonRow{{Chats: []ChatRef{annaWA, anna}}}},
		FolderRow{Name: "Telegram", Rules: FolderRules{Networks: []string{"telegram"}}, People: []FolderPersonRow{{Chats: []ChatRef{team2}, Excluded: true}}},
	)
	require.Equal(t, 2, res.Folders)
	got := folders(t, s)
	require.Equal(t, []string{"Family", "Telegram"}, names(got))
	require.Equal(t, "heart", got[0].Icon)
	require.Equal(t, FolderRules{Networks: []string{"telegram"}}, got[1].Rules)
	require.Equal(t, []FolderMember{{got[0].ID, p, false}, {got[1].ID, q, true}}, members(t, s))
}

func TestImportTwiceAddsNothing(t *testing.T) {
	s := open(t)
	p := linked(t, s, anna)
	row := FolderRow{Name: "Family", People: []FolderPersonRow{{Chats: []ChatRef{anna}}}}
	require.Equal(t, 1, importFolders(t, s, row).Folders)
	require.Equal(t, 0, importFolders(t, s, row).Folders)
	require.Len(t, folders(t, s), 1)
	require.Equal(t, 1, rows(t, s, "um_folder_person"))
	require.Equal(t, p, members(t, s)[0].PersonID)
}

func TestAFolderTheOwnerHasWithTheSameNameIsLeftAlone(t *testing.T) {
	s := open(t)
	p := linked(t, s, anna)
	q := linked(t, s, team2)
	mine := newFolder(t, s, " family ", FolderRules{UnreadOnly: true})
	require.NoError(t, s.AddToFolder(ctx, mine, q))
	only := newFolder(t, s, "Only here")
	res := importFolders(t, s,
		FolderRow{Name: "Family", Icon: "heart", Rules: FolderRules{GroupsOnly: true}, People: []FolderPersonRow{{Chats: []ChatRef{anna}}}},
		FolderRow{Name: "New", People: []FolderPersonRow{{Chats: []ChatRef{anna}}}})
	require.Equal(t, 1, res.Folders)
	got := folders(t, s)
	require.Equal(t, []string{"family", "Only here", "New"}, names(got), "nothing removed, the new one last")
	require.Equal(t, "star", got[0].Icon)
	require.Equal(t, FolderRules{UnreadOnly: true}, got[0].Rules)
	require.Equal(t, []FolderMember{{mine, q, false}, {got[2].ID, p, false}}, members(t, s))
	require.NotZero(t, only)
}

func TestImportSkipsPeopleItCannotFindAndKeepsTheFolder(t *testing.T) {
	s := open(t)
	p := linked(t, s, anna)
	importFolders(t, s, FolderRow{Name: "F", People: []FolderPersonRow{
		{Chats: []ChatRef{{"telegram", "unknown"}}}, {Chats: []ChatRef{{"telegram", "unknown"}, anna}}, {}}})
	require.Equal(t, []string{"F"}, names(folders(t, s)))
	require.Equal(t, []FolderMember{{folders(t, s)[0].ID, p, false}}, members(t, s), "one chat of a person is enough")
}

func TestImportPutsEachOfTheChatsPeopleInWhenTheyAreSeparateHere(t *testing.T) {
	s := open(t)
	p := linked(t, s, anna)
	q := linked(t, s, annaWA)
	importFolders(t, s, FolderRow{Name: "F", People: []FolderPersonRow{{Chats: []ChatRef{anna, annaWA}}}})
	f := folders(t, s)[0].ID
	require.Equal(t, []FolderMember{{f, p, false}, {f, q, false}}, members(t, s))
}

func TestImportRefusesAFolderWithNoName(t *testing.T) {
	s := open(t)
	res := importFolders(t, s, FolderRow{Name: " "}, FolderRow{Name: "Ok"})
	require.Equal(t, 1, res.Folders, "a damaged row does not stop the rest")
	require.Equal(t, []string{"Ok"}, names(folders(t, s)))
}
