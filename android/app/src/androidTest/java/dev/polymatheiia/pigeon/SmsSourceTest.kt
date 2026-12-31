package dev.polymatheiia.pigeon

import android.provider.Telephony
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SmsSourceTest {
    private val written = mutableListOf<String>()
    private lateinit var source: SmsSource

    // Numbers of this run only, so that a row left by another run cannot be taken for this one's.
    private val now = System.currentTimeMillis()
    private val number = "+1202555" + (now % 900 + 100) + "1"
    private val other = "+1202555" + (now % 900 + 100) + "2"
    private val bank = "BANK" + now % 100_000

    @Before
    fun hold() {
        assumeSmsEmulator()
        holdSmsRole()
        source = SmsSource(context) { _, _ -> }
    }

    @After
    fun remove() {
        if (!SmsRole.offered(context)) return
        source.close()
        deleteSms(written)
        Engine.reset()
    }

    private fun put(address: String, body: String, atMS: Long, type: Int = Telephony.Sms.MESSAGE_TYPE_INBOX, read: Boolean = true) =
        putSms(address, body, atMS, type, read).also { written += it }

    private fun chat(name: String) = source.chats().single { it.name == name }

    @Test
    fun threadsAreNewestFirstWithPreviewAndUnread() {
        put(number, "first", now - 3000)
        put(other, "older thread", now - 2000, read = false)
        put(number, "my answer", now - 1000, type = Telephony.Sms.MESSAGE_TYPE_SENT)
        val mine = source.chats().filter { it.name == number || it.name == other }
        assertEquals(listOf(number, other), mine.map { it.name })
        assertEquals("my answer", mine[0].preview)
        assertEquals(now - 1000, mine[0].lastActivityMS)
        assertEquals(now - 3000, mine[0].lastIncomingMS)
        assertFalse(mine[0].unread)
        assertTrue(mine[1].unread)
        assertEquals("sms", mine[0].key.network)
    }

    @Test
    fun aTextFromNobodyCanStillBeOpened() {
        val id = SmsStore.insertIncoming(context, Incoming("", "from nobody $now", now, -1, now))!!
        written += id
        val thread = SmsStore.threadOf(context, id).orEmpty()
        assertTrue(source.messages(thread, 0).any { it.id == id })
        assertEquals(context.getString(R.string.mms_unknown_sender), source.chats().single { it.key.id == thread }.name)
    }

    @Test
    fun pagesDoNotSkipMessagesOfTheSameTime() {
        // The 10th and 11th oldest share a time, which is where the newest page of 50 ends.
        val ids = (0 until 60).map { put(number, "m$it", now - 100_000 + if (it == 10) 9 else it) }
        val thread = chat(number).key.id
        val newest = source.messages(thread, 0)
        val older = source.messages(thread, newest.first().timestampMS, newest.first().id)
        assertEquals(50, newest.size)
        assertEquals(ids, (older + newest).map { it.id })
        assertTrue(source.nothingOlder(thread).not() || older.size < 50)
    }

    @Test
    fun aMessageSaysWhoSentItAndHowItFared() {
        put(number, "in", now - 3000)
        put(number, "out", now - 2000, type = Telephony.Sms.MESSAGE_TYPE_SENT)
        put(number, "going", now - 1000, type = Telephony.Sms.MESSAGE_TYPE_OUTBOX)
        put(number, "lost", now, type = Telephony.Sms.MESSAGE_TYPE_FAILED)
        val messages = source.messages(chat(number).key.id, 0)
        assertEquals(listOf(false, true, true, true), messages.map { it.fromMe })
        assertEquals(listOf("", "sent", "pending", "failed"), messages.map { it.status })
    }

    @Test
    fun aNamedSenderHasNoPhoneAndNoSuggestion() {
        put(bank, "hello", now)
        put("12345", "code $now", now)
        put(number, "hi", now)
        assertEquals("", chat(bank).phone)
        assertEquals("", source.chats().single { it.name == "12345" }.phone)
        assertEquals(number, chat(number).phone)
    }

    @Test
    fun searchFindsTextAndName() {
        put(bank, "your 100% code_$now", now)
        put(number, "something else", now)
        val byText = source.searchMessages("100% code_$now")
        assertEquals(listOf("your 100% code_$now"), byText.map { it.text })
        assertEquals(bank, byText.single().chatName)
        assertTrue(source.searchMessages(bank).any { it.isChat && it.chatName == bank })
    }

    @Test
    fun markReadClearsUnreadInTheStore() {
        put(number, "unread", now, read = false)
        val thread = chat(number).key.id
        source.markRead(thread)
        assertFalse(chat(number).unread)
    }

    @Test
    fun withoutTheRoleThereIsNoSmsNetwork() {
        SmsRole.heldForTest = false
        openEngine()
        fun networks() = Engine.inbox(Engine.api(context)).sources.map { it.network }
        assertFalse("sms" in networks())
        SmsRole.heldForTest = null
        Engine.refreshSms(context)
        assertTrue("sms" in networks())
        SmsRole.heldForTest = false
        Engine.refreshSms(context)
        assertFalse("sms" in networks())
    }
}
