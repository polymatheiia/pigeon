package dev.polymatheiia.pigeon

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** A source to run the contract on, with the means to fill it. */
interface SourceWorld {
    val source: Source
    val events: List<SourceEvent>
    val pageSize: Int
    fun chat(name: String, request: Boolean = false): String
    fun say(chat: String, label: String, body: String, atMS: Long, fromMe: Boolean = false)

    /** What the network was handed to send, in order. */
    fun sent(): List<String>
    fun now(): Long
    fun advance(ms: Long)
    fun close()
}

/**
 * What a [Source] that keeps its messages in an engine (Messenger, WhatsApp, Instagram) does, by the same scenarios as
 * [ChatContract] but as the app sees them. It runs on [FakeSource], which every screen test uses as another network, and
 * on the adapter over [FakeEngineApi]; so the second network of a test is held to what the first is. Telegram is not
 * here: it orders a page by its own message numbers, not by time and ID, and holds scheduled messages on its server
 * (its own tests: `TelegramMessagesTest`, `TelegramOrganiseTest`).
 */
abstract class SourceContract {
    abstract fun world(): SourceWorld

    private val worlds = mutableListOf<SourceWorld>()

    @After fun closeWorlds() = worlds.forEach { it.close() }

    private fun open() = world().also { worlds += it }

    private fun SourceWorld.page(chat: String, beforeMS: Long = 0, beforeID: String = "") = source.messages(chat, beforeMS, beforeID)

    private fun SourceWorld.walk(chat: String): List<Message> {
        var out = emptyList<Message>()
        var beforeMS = 0L
        var beforeID = ""
        while (true) {
            val page = page(chat, beforeMS, beforeID)
            if (page.isEmpty()) return out
            out = page + out
            beforeMS = page[0].timestampMS
            beforeID = page[0].id
        }
    }

    private fun List<Message>.bodies() = map { it.body }

    @Test
    fun messagesAreOldestFirstAndACursorTakesWhatIsOlderByTimeThenID() {
        val w = open()
        val chat = w.chat("anna")
        w.say(chat, "a", "one", 1_000)
        w.say(chat, "d", "four", 2_000)
        w.say(chat, "c", "three", 2_000)
        w.say(chat, "b", "two", 2_000)
        w.say(chat, "e", "five", 3_000, fromMe = true)
        val whole = w.walk(chat)
        assertEquals(5, whole.size)
        for (i in 1 until whole.size) {
            val a = whole[i - 1]
            val b = whole[i]
            assertTrue("order at $i", a.timestampMS < b.timestampMS || (a.timestampMS == b.timestampMS && a.id < b.id))
        }
        assertEquals(listOf(false, false, false, false, true), whole.map { it.fromMe })
        whole.forEachIndexed { i, m ->
            assertEquals("cursor at ${m.body}", whole.take(i).takeLast(w.pageSize).bodies(), w.page(chat, m.timestampMS, m.id).bodies())
        }
        assertEquals(whole.filter { it.timestampMS < 2_000 }.takeLast(w.pageSize).bodies(), w.page(chat, 2_000).bodies())
        assertEquals(emptyList<String>(), w.page(chat, 1_000).bodies())
        assertEquals(whole.takeLast(w.pageSize).bodies(), w.page(chat, 0, whole[2].id).bodies())
    }

    @Test
    fun aPageIsTheNewestBeforeTheCursorAndWalkingBackSkipsNone() {
        val w = open()
        val chat = w.chat("anna")
        val total = w.pageSize + 5
        for (i in 0 until total) w.say(chat, "m%02d".format(i), "msg %02d".format(i), 10_000L + (i / 2) * 1000)
        val first = w.page(chat)
        assertEquals(w.pageSize, first.size)
        assertEquals("msg %02d".format(total - 1), first.last().body)
        val walked = w.walk(chat)
        assertEquals(total, walked.size)
        assertEquals((0 until total).map { "msg %02d".format(it) }, walked.bodies().sorted())
    }

    @Test
    fun sendKeepsTheMessageAsSentAndReturnsItsID() {
        val w = open()
        val chat = w.chat("anna")
        w.say(chat, "a", "hello", 1_000)
        val id = w.source.send(chat, "yo")
        val last = w.page(chat).last()
        assertEquals(id, last.id)
        assertEquals("yo", last.body)
        assertTrue(last.fromMe)
        assertEquals("sent", last.status)
        assertEquals("yo", w.source.chats().single { it.key.id == chat }.preview)
        assertThrows(Exception::class.java) { w.source.send("!nothing:local", "x") }
    }

    @Test
    fun markReadClearsUnreadAndSaysSoOnce() {
        val w = open()
        val chat = w.chat("anna")
        w.say(chat, "a", "hello", 1_000)
        assertTrue(w.source.chats().single { it.key.id == chat }.unread)
        val before = w.events.count { it.type == "read" }
        w.source.markRead(chat)
        assertFalse(w.source.chats().single { it.key.id == chat }.unread)
        assertEquals(before + 1, w.events.count { it.type == "read" })
        w.source.markRead(chat)
        assertEquals("nothing changed, nothing said", before + 1, w.events.count { it.type == "read" })
        assertThrows(Exception::class.java) { w.source.markRead("!nothing:local") }
    }

    @Test
    fun searchFindsChatsByNameAndMessagesByTextNewestFirst() {
        val w = open()
        val hello = w.chat("hello anna")
        val bob = w.chat("bob")
        val request = w.chat("hello stranger", request = true)
        w.say(bob, "b1", "Hello there", 5_000)
        w.say(bob, "b2", "Caf\u00e9 au lait", 1_500)
        w.say(hello, "a1", "see you", 2_000, fromMe = true)
        w.say(request, "r1", "hello hello", 9_000)
        val hits = w.source.searches!!.searchMessages("HELLO")
        assertEquals(listOf(false, true), hits.map { it.isChat })
        assertEquals(bob, hits[0].key.id)
        assertEquals("Hello there", hits[0].text)
        assertEquals(hello, hits[1].key.id)
        assertEquals("hello anna", hits[1].chatName)
        assertFalse(hits.any { it.key.id == request })
        assertEquals(1, w.source.searches!!.searchMessages("the").size)
        assertEquals(0, w.source.searches!!.searchMessages("ere").size)
        assertEquals(1, w.source.searches!!.searchMessages("hello there").size)
        assertEquals(1, w.source.searches!!.searchMessages("CAFE").size)
        assertEquals(0, w.source.searches!!.searchMessages("  ").size)
    }

    @Test
    fun scheduledMessagesKeepTheEnginesRules() {
        val w = open()
        val s = w.source.schedules!!
        val chat = w.chat("anna")
        val request = w.chat("stranger", request = true)
        val at = w.now() + 3_600_000
        assertThrows("empty", Exception::class.java) { s.schedule(chat, "  ", at) }
        assertThrows("past", Exception::class.java) { s.schedule(chat, "x", w.now() - 60_000) }
        assertThrows("unknown chat", Exception::class.java) { s.schedule("!nothing:local", "x", at) }
        assertThrows("a request", Exception::class.java) { s.schedule(request, "x", at) }
        assertEquals(0, s.scheduled().size)
        val later = s.schedule(chat, "later", at + 5000)
        val sooner = s.schedule(chat, "sooner", at)
        assertEquals(ScheduleState.SCHEDULED, later.state)
        assertEquals(chat, later.key.id)
        assertEquals(listOf("sooner", "later"), s.scheduled().map { it.body })
        assertEquals(at, s.nextDueMS())
        s.editScheduled(later.id, "edited")
        assertThrows(Exception::class.java) { s.editScheduled(later.id, " ") }
        assertThrows(Exception::class.java) { s.editScheduled("nope", "x") }
        s.moveScheduled(later.id, at - 1000)
        assertThrows(Exception::class.java) { s.moveScheduled(later.id, w.now() - 60_000) }
        assertEquals(listOf("edited", "sooner"), s.scheduled().map { it.body })
        s.cancelScheduled(sooner.id)
        assertThrows(Exception::class.java) { s.cancelScheduled(sooner.id) }
        val id = s.sendScheduledNow(later.id)
        assertEquals(0, s.scheduled().size)
        assertEquals(id, w.page(chat).last().id)
        assertEquals("edited", w.page(chat).last().body)
        assertThrows(Exception::class.java) { s.sendScheduledNow(later.id) }
        assertEquals(listOf("edited"), w.sent())
    }

    @Test
    fun runDueSendsWhatIsDueAndOnlyThat() {
        val w = open()
        val chat = w.chat("anna")
        val s = w.source.schedules!!
        s.schedule(chat, "due", w.now() + 300)
        s.schedule(chat, "not yet", w.now() + 3_600_000)
        s.runDue()
        assertEquals(emptyList<String>(), w.sent())
        w.advance(450)
        s.runDue()
        s.runDue()
        assertEquals(listOf("due"), w.sent())
        assertEquals(listOf("not yet"), s.scheduled().map { it.body })
        assertEquals("due", w.page(chat).last().body)
    }
}

class FakeSourceContractTest : SourceContract() {
    override fun world(): SourceWorld = object : SourceWorld {
        private val log = java.util.concurrent.CopyOnWriteArrayList<SourceEvent>()
        val fake = FakeSource("fake", "Fake").also { it.emit = { json -> log += parseEvent(json) } }
        override val source: Source get() = fake
        override val events: List<SourceEvent> get() = log
        override val pageSize get() = 2
        override fun chat(name: String, request: Boolean) = "!$name:fake".also {
            fake.addChat(it, name, request = request)
            fake.pageLimit = pageSize
        }
        override fun say(chat: String, label: String, body: String, atMS: Long, fromMe: Boolean) {
            if (fromMe) fake.addStored(chat, label, body, atMS, fromMe = true) else fake.deliver(chat, label, body, atMS)
        }
        override fun sent() = fake.sent.map { it.second }
        override fun now() = fake.nowMS
        override fun advance(ms: Long) {
            fake.nowMS += ms
        }
        override fun close() {}
    }
}

class EngineAdapterSourceContractTest : SourceContract() {
    override fun world(): SourceWorld = object : SourceWorld {
        private val log = java.util.concurrent.CopyOnWriteArrayList<SourceEvent>()
        val fake = FakeEngineApi().also { it.listener = { json -> log += parseEvent(json) } }
        override val source: Source = EngineSource.messenger(fake)
        override val events: List<SourceEvent> get() = log
        override val pageSize get() = fake.pageSize
        override fun chat(name: String, request: Boolean) = "!$name:fake".also { fake.addChat(it, name, request = request) }
        override fun say(chat: String, label: String, body: String, atMS: Long, fromMe: Boolean) {
            if (fromMe) fake.add(chat, label, body, atMS, fromMe = true, status = "sent") else fake.deliver(chat, label, body, atMS)
        }
        override fun sent() = fake.sent.toList()
        override fun now() = fake.nowMS
        override fun advance(ms: Long) {
            fake.nowMS += ms
        }
        override fun close() = fake.close()
    }
}

/** What differs between the networks one EngineSource serves, and nothing else. */
class EngineConfigTest {
    private val api = FakeEngineApi()

    @Test
    fun eachNetworkHasItsOwnIDLabelNoticeLimitAndVoice() {
        val messenger = EngineSource.messenger(api)
        assertEquals(listOf("messenger", "Messenger", "not end-to-end encrypted", 100_000_000L, VoiceFormat.M4A),
            listOf(messenger.network, messenger.label, messenger.groupNotice, messenger.maxFileBytes, messenger.voice))
        // With two accounts, so that the labels tell them apart.
        wipeAccounts(NetworkKind.WHATSAPP)
        Accounts.mark(context, "whatsapp1")
        Accounts.mark(context, "whatsapp2")
        val whatsApp = whatsAppSource("whatsapp2", api)
        assertEquals(listOf("whatsapp2", "WhatsApp 2", "", 100_000_000L, VoiceFormat.OGG_OPUS),
            listOf(whatsApp.network, whatsApp.label, whatsApp.groupNotice, whatsApp.maxFileBytes, whatsApp.voice))
        api.accountName = "+4912345"
        assertEquals("the label follows the account", "WhatsApp 2 +4912345", whatsApp.label)
        assertEquals("Named", whatsAppSource("whatsapp1", api) { "Named" }.label)
        val instagram = instagramSource(api)
        assertEquals(listOf("instagram", "Instagram", "not end-to-end encrypted", 25_000_000L, VoiceFormat.M4A),
            listOf(instagram.network, instagram.label, instagram.groupNotice, instagram.maxFileBytes, instagram.voice))
        wipeAccounts(NetworkKind.WHATSAPP)
    }
}

/** A source says what it can do by what it offers; nothing asks what kind of source it is. */
class CapabilityTest {
    private val bare = object : Source by FakeSource("plain", "Plain") {
        override val searches: Searchable? = null
        override val schedules: Schedulable? = null
    }

    @Test
    fun aSourceWithNeitherIsSkippedByASearchAndRefusesToSchedule() {
        val fake = FakeSource("other", "Other").also { it.addChat("o1", "Otto") }
        val inbox = Inbox(listOf(bare, fake))
        val (hits, failures) = inbox.search("otto")
        assertEquals(listOf("o1"), hits.map { it.key.id })
        assertEquals(emptyList<String>(), failures)
        assertThrows(UnsupportedOperationException::class.java) { bare.scheduler() }
    }

    @Test
    fun theEngineSourcesAndTelegramOfferBoth() {
        val engine = EngineSource.messenger(FakeEngineApi())
        assertTrue(engine.searches === engine && engine.schedules === engine)
        val fake = FakeSource()
        assertTrue(fake.searches != null && fake.schedules != null)
    }
}
