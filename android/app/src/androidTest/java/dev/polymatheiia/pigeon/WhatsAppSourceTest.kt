package dev.polymatheiia.pigeon

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class WhatsAppSourceTest {
    private val messenger = FakeEngineApi().apply {
        addChat("c1", "Messenger Bob")
        add("c1", "m1", "from messenger", 1000)
    }
    private val one = FakeEngineApi().apply {
        addChat("c1", "Amy One")
        add("c1", "a1", "from one", 2000)
    }
    private val two = FakeEngineApi().apply {
        addChat("c1", "Cat Two")
        add("c1", "b1", "from two", 3000)
    }

    @Before
    fun fresh() = wipeAccounts(NetworkKind.WHATSAPP)

    @After
    fun clean() {
        Engine.reset()
        wipeAccounts(NetworkKind.WHATSAPP)
    }

    private fun inbox(): Inbox {
        useWhatsApp(messenger, "whatsapp1" to one, "whatsapp2" to two)
        openEngine()
        return Engine.inbox(messenger)
    }

    @Test
    fun labelsAreTheAccountsOwn() {
        val inbox = inbox()
        assertEquals(listOf("Messenger", "WhatsApp 1", "WhatsApp 2"), inbox.sources.map { it.label })
        one.accountName = "+48111"
        assertEquals("WhatsApp 1 +48111", inbox.source("whatsapp1").label)
        assertEquals("WhatsApp 2", inbox.source("whatsapp2").label)
    }

    @Test
    fun chatsOfBothAccountsMergeNewestFirst() {
        val (chats, failures) = inbox().chats()

        assertEquals(emptyList<String>(), failures)
        assertEquals(
            listOf(ChatKey("whatsapp2", "c1"), ChatKey("whatsapp1", "c1"), ChatKey("messenger", "c1")),
            chats.map { it.key },
        )
        assertEquals(listOf("Cat Two", "Amy One", "Messenger Bob"), chats.map { it.name })
    }

    @Test
    fun sendGoesToTheChatsAccount() {
        val inbox = inbox()
        inbox.source("whatsapp2").send("c1", "to two")
        inbox.source("whatsapp1").send("c1", "to one")
        inbox.source("messenger").send("c1", "to messenger")

        assertEquals(listOf("to two"), two.sent)
        assertEquals(listOf("to one"), one.sent)
        assertEquals(listOf("to messenger"), messenger.sent)
    }

    @Test
    fun retryAndMarkReadGoToTheChatsAccount() {
        one.addChat("c2", "Failed", unread = true)
        two.addChat("c2", "Failed", unread = true)
        two.add("c2", "f1", "lost", 4000, fromMe = true, status = "failed")
        one.add("c2", "f1", "lost", 4000, fromMe = true, status = "failed")
        val inbox = inbox()

        inbox.source("whatsapp2").retry("f1")
        inbox.source("whatsapp2").markRead("c2")

        assertEquals(listOf("f1"), two.retried)
        assertEquals(emptyList<String>(), one.retried)
        assertEquals(emptyList<String>(), messenger.retried)
        assertEquals(listOf("c2"), two.markedRead)
        assertEquals(emptyList<String>(), one.markedRead)
    }

    @Test
    fun acceptAndDeleteGoToTheChatsAccount() {
        two.addChat("r1", "Stranger", request = true)
        one.addChat("r1", "Stranger", request = true)
        val inbox = inbox()

        inbox.source("whatsapp2").acceptRequest("r1")
        inbox.source("whatsapp1").deleteRequest("r1")

        assertEquals(listOf("r1"), two.accepted)
        assertEquals(emptyList<String>(), one.accepted)
        assertEquals(listOf("r1"), one.deleted)
        assertEquals(emptyList<String>(), two.deleted)
    }

    @Test
    fun eventsAreRoutedByNetwork() {
        inbox()
        val seen = CopyOnWriteArrayList<SourceEvent>()
        val listener: (String) -> Unit = { seen.add(parseEvent(it)) }
        Engine.listen(listener)

        two.deliver("c1", "b2", "again", 4000)
        one.deliver("c1", "a2", "also", 5000)
        messenger.deliver("c1", "m2", "and", 6000)

        eventually {
            assertEquals(
                listOf(ChatKey("whatsapp2", "c1"), ChatKey("whatsapp1", "c1"), ChatKey("messenger", "c1")),
                seen.map { it.key },
            )
        }
        Engine.unlisten(listener)
    }

    @Test
    fun oneAccountHaltedOtherRuns() {
        val inbox = inbox()
        one.haltedCode = "wa-temporary-ban"

        assertEquals("wa-temporary-ban", inbox.source("whatsapp1").state().stopped)
        assertEquals("", inbox.source("whatsapp2").state().stopped)
        assertEquals("", inbox.source("messenger").state().stopped)
        // The stopped one is still listed: the others do not depend on it.
        val (chats, failures) = inbox.chats()
        assertEquals(3, chats.size)
        assertEquals(emptyList<String>(), failures)
        assertEquals("to two", inbox.source("whatsapp2").run { send("c1", "to two"); two.sent.single() })
    }

    @Test
    fun slotsAreAddedOnce() {
        assertEquals(emptyList<String>(), Accounts.added(context, NetworkKind.WHATSAPP))
        Accounts.mark(context, "whatsapp2")
        Accounts.mark(context, "whatsapp1")
        Accounts.mark(context, "whatsapp1")

        assertEquals(listOf("whatsapp1", "whatsapp2"), Accounts.added(context, NetworkKind.WHATSAPP))
        assertTrue(File(context.filesDir, "whatsapp1").isDirectory)
        assertFalse(runCatching { Accounts.mark(context, "whatsapp6") }.isSuccess)
        assertEquals(listOf("whatsapp1", "whatsapp2"), Accounts.added(context, NetworkKind.WHATSAPP))
    }

    @Test
    fun nothingOpensForUnaddedSlots() {
        assertEquals(0, Engine.accountSources(context).size)
        Accounts.mark(context, "whatsapp2")
        assertEquals(1, Engine.accountSources(context).size)
    }

    @Test
    fun keysAreSeparate() {
        val keys = listOf("whatsapp1", "whatsapp2").map { slot ->
            File(context.filesDir, "$slot.key").also { Accounts.dir(context, slot).mkdirs() }
            DatabaseKey.load(File(context.filesDir, "$slot.key"), File(Accounts.dir(context, slot), "um.db"))
        }

        assertTrue(File(context.filesDir, "whatsapp1.key").exists())
        assertTrue(File(context.filesDir, "whatsapp2.key").exists())
        assertEquals(32, keys[0].size)
        assertNotEquals(keys[0].toList(), keys[1].toList())
        // A second load of an account's key gives that account's key again.
        assertArrayEquals(keys[0], DatabaseKey.load(File(context.filesDir, "whatsapp1.key"), File(context.filesDir, "x")))
    }
}
