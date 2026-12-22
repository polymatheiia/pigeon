package dev.polymatheiia.pigeon

import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the chat list shows, and what a load and a choice make of it, with no screen: the controller and the chrome say it. */
class ChatListControllerTest {
    private fun chat(id: String, unread: Boolean = false, request: Boolean = false, snoozedUntil: Long = 0) =
        Chat(ChatKey("messenger", id), id, "", 1000, unread = unread, request = request, snoozedUntilMS = snoozedUntil)

    private fun row(vararg chats: Chat) =
        PersonRow(0, chats.first().name, "", 1000, chats.any { it.unread }, false, chats.first().request, chats.first().key, chats.toList())

    private fun data(rows: List<PersonRow>, folders: List<Folder> = emptyList(), selected: Long = 0, folderRows: List<PersonRow>? = null) =
        ChatListState(rows, mapOf("messenger" to "Messenger"), emptyList(), SourceState(), true, false, folders = folders, selectedFolder = selected, folderRows = folderRows)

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
        assertEquals("No chats yet. Log in to a network above.", c.emptyText())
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
        c.more = true
        val state = Bundle().also(c::save)
        val again = ChatListController(state)
        assertEquals(ChatFilter.SNOOZED, again.filter)
        assertEquals(9L, again.folderId)
        assertTrue(again.more)
    }

    @Test
    fun theChromeIsWhatTheLoadHaltAndPhoneSay() {
        val base = data(listOf(plain))
        val quiet = ChatListChrome.of(base, "", unfinishedLogin = false, backgroundExempt = true)
        assertEquals(false, quiet.logIn)
        assertEquals(false, quiet.allowBackground)
        assertEquals(true, quiet.addInstagram)
        val loggedOut = ChatListState(listOf(plain), emptyMap(), emptyList(), SourceState(reconnectable = true, waitingUntilMS = 9), false, true, freeSlot = "whatsapp1", telegramLogin = "Log in to Telegram", instagramAdded = true, instagramLogin = "Continue login to Instagram")
        val chrome = ChatListChrome.of(loggedOut, "", unfinishedLogin = false, backgroundExempt = false)
        assertEquals(true, chrome.logIn)
        assertEquals("Log in", chrome.logInText)
        assertEquals(true, chrome.reconnect)
        assertEquals(9L, chrome.messengerWaitingUntilMS)
        assertEquals(true, chrome.addWhatsApp)
        assertEquals(false, chrome.addInstagram)
        assertEquals("Continue login to Instagram", chrome.logInInstagram)
        assertEquals("Log in to Telegram", chrome.logInTelegram)
        assertEquals(true, chrome.allowBackground)
        assertEquals(true, chrome.notice)
        // An unfinished step changes its words.
        assertEquals("Continue login", ChatListChrome.of(base, "", unfinishedLogin = true, backgroundExempt = true).logInText)
        assertNull(ChatListChrome.of(base, "", false, true).logInInstagram)
    }

    /** The banner says "log in again", so the button to do it is there, though the old login is still stored. */
    @Test
    fun aStopThatALoginEndsOffersOne() {
        val base = data(listOf(plain))
        for (code in listOf("logged-out", "checkpoint", "challenge", "consent")) {
            val chrome = ChatListChrome.of(base, code, unfinishedLogin = false, backgroundExempt = true)
            assertEquals(code, true, chrome.logIn)
            assertEquals(code, "Log in again", chrome.logInText)
        }
        for (code in listOf("suspended", "rate-limited", "send-rejected")) {
            assertEquals(code, false, ChatListChrome.of(base, code, false, true).logIn)
        }
    }

    /** Reconnect is the way out of a stop that says nothing about the account, whatever its code. */
    @Test
    fun aStopThatReconnectEndsOffersNoLogin() {
        val offline = ChatListState(listOf(plain), emptyMap(), emptyList(), SourceState(stopped = "M_UNKNOWN", reconnectable = true), true, false)
        assertEquals(false, ChatListChrome.of(offline, "M_UNKNOWN", false, true).logIn)
    }

    /** The layout starts every control the chrome decides hidden, as [ChatListChrome.HIDDEN] says: one rule, not two that agree by luck. */
    @Test
    fun theLayoutStartsWhereTheChromeBeforeTheFirstLoadIs() {
        val layout = LayoutInflater.from(ContextThemeWrapper(context, R.style.App)).inflate(R.layout.chat_list, null)
        fun shown(id: Int) = layout.findViewById<View>(id).visibility == View.VISIBLE
        val hidden = ChatListChrome.HIDDEN
        assertEquals(hidden.logIn, shown(R.id.log_in))
        assertEquals(hidden.addWhatsApp, shown(R.id.add_whatsapp))
        assertEquals(hidden.addInstagram, shown(R.id.add_instagram))
        assertEquals(hidden.logInInstagram != null, shown(R.id.log_in_instagram))
        assertEquals(hidden.logInTelegram != null, shown(R.id.log_in_telegram))
        assertEquals(hidden.allowBackground, shown(R.id.allow_background))
        assertEquals(hidden.notice, shown(R.id.notice))
        assertEquals(hidden.messengerWaitingUntilMS > 0, shown(R.id.connection))
        assertEquals(hidden.reconnect, shown(R.id.reconnect))
        // The less used actions start closed, as the controller starts.
        assertEquals(ChatListController().more, shown(R.id.more_panel))
    }
}
