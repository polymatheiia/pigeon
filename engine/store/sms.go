package store

import "slices"

// NetworkSMS is the network of the phone's text messages. The app reads them
// from the phone's own store, and a chat's ID is a row number there: on another
// phone the same ID is another conversation, so no backup holds or restores one.
const NetworkSMS = "sms"

// refsWithoutSMS returns a copy of refs without the chats of that network.
func refsWithoutSMS(refs []ChatRef) []ChatRef {
	return slices.DeleteFunc(slices.Clone(refs), func(c ChatRef) bool { return c.Network == NetworkSMS })
}

func foldersWithoutSMS(folders []FolderRow) []FolderRow {
	folders = slices.Clone(folders)
	for i, f := range folders {
		var people []FolderPersonRow
		for _, p := range f.People {
			if p.Chats = refsWithoutSMS(p.Chats); len(p.Chats) > 0 {
				people = append(people, p)
			}
		}
		folders[i].People = people
	}
	return folders
}
