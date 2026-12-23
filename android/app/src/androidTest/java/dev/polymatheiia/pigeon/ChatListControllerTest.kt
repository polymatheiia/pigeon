package dev.polymatheiia.pigeon

import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Test

/** What the chat list shows, and what a load and a choice make of it, with no screen: the controller says it. */
class ChatListControllerTest {
    private fun chat(id: String, unread: Boolean = false, request: Boolean = false, snoozedUntil: Long = 0) =
        Chat(ChatKey("messenger", id), id, "", 1000, unread = unread, request = request, snoozedUntilMS = snoozedUntil)

    private fun row(vararg chats: Chat) =
        PersonRow(0, chats.first().name, "", 1000, chats.any { it.unread }, false, chats.first().request, chats.first().key, chats.toList())

    private fun data(rows: List<PersonRow>, folders: List<Folder> = emptyList(), selected: Long = 0, folderRows: List<PersonRow>? = null) =
        ChatListState(rows, mapOf("messenger" to "Messenger"), emptyList(), folders = folders, selectedFolder = selected, folderRows = folderRows)

    private fun folder(id: Long, name: String) = Folder(id, name, "", 0, FolderRules(), 1, 0, 0)

    private val plain = row(chat("a"))
    private val unread = row(chat("b", unread = true))
    private val request = row(chat("c", request = true))
    private val snoozed = row(chat("d", snoozedUntil = 5))

    private fun ids(items: List<ListItem>) = items.filterIsInstance<ListItem.Row>().map { it.row.primary.key.id }

    @Test
    fun eachChipShowsItsRowsAndCountsTheRequests() {
        val c = ChatListController()
        c.load(data(listOf(plain, unread, request, snoozed)))
        assertEquals(listOf("a", "b"), ids(c.items()))
        c.filter = ChatFilter.UNREAD
        assertEquals(listOf("b"), ids(c.items()))
        c.filter = ChatFilter.SNOOZED
        assertEquals(listOf("d"), ids(c.items()))
        c.filter = ChatFilter.REQUESTS
        assertEquals(listOf("c"), ids(c.items()))
        assertEquals("Requests (1)", c.chipText(ChatFilter.REQUESTS))
        assertEquals("Unread", c.chipText(ChatFilter.UNREAD))
    }

    @Test
    fun anEmptyListSaysWhyPerChipAndPerFolder() {
        val c = ChatListController()
        c.load(data(emptyList()))
        assertEquals("No chats yet. Log in to a network in Settings.", c.emptyText())
        c.filter = ChatFilter.UNREAD
        assertEquals("Nothing unread.", c.emptyText())
        c.filter = ChatFilter.SNOOZED
        assertEquals("Nothing is snoozed.", c.emptyText())
        c.filter = ChatFilter.REQUESTS
        assertEquals("No message requests.", c.emptyText())
        c.filter = ChatFilter.ALL
        c.folderId = 7
        c.load(data(emptyList(), listOf(folder(7, "Work")), selected = 7, folderRows = emptyList()))
        assertEquals("Nobody is in Work. Long-press a chat and choose Add to folder.", c.emptyText())
    }

    @Test
    fun aFolderThatIsGoneIsAllAndAStaleLoadKeepsTheOldRows() {
        val c = ChatListController()
        c.folderId = 7
        c.load(data(listOf(plain), listOf(folder(8, "Family"))))
        assertEquals(0L, c.folderId)
        assertEquals(listOf("a"), ids(c.items()))
        // A load that began before the tab was chosen: its rows are of another folder, so the rows of everyone show until the next one.
        c.folderId = 8
        c.load(data(listOf(plain, unread), listOf(folder(8, "Family")), selected = 0, folderRows = listOf(unread)))
        assertEquals(listOf("a", "b"), ids(c.items()))
        c.load(data(listOf(plain, unread), listOf(folder(8, "Family")), selected = 8, folderRows = listOf(unread)))
        assertEquals(listOf("b"), ids(c.items()))
    }

    @Test
    fun theTabsCountAllOverEveryoneWhateverFolderIsChosen() {
        val c = ChatListController()
        c.load(data(listOf(plain, unread, request), listOf(folder(8, "Family")), selected = 8, folderRows = listOf(plain)))
        assertEquals(listOf("All (1)", "Family"), c.tabs().map { it.text })
    }

    @Test
    fun theChoicesSurviveARotation() {
        val c = ChatListController()
        c.filter = ChatFilter.SNOOZED
        c.folderId = 9
        val state = Bundle().also(c::save)
        val again = ChatListController(state)
        assertEquals(ChatFilter.SNOOZED, again.filter)
        assertEquals(9L, again.folderId)
    }

    /** The layout starts the line about the networks hidden, so that nothing flashes before the first load. */
    @Test
    fun theLayoutStartsWithoutTheNetworksLine() {
        val layout = LayoutInflater.from(ContextThemeWrapper(context, R.style.App)).inflate(R.layout.chat_list, null)
        assertEquals(View.GONE, layout.findViewById<View>(R.id.networks_line).visibility)
    }
}
