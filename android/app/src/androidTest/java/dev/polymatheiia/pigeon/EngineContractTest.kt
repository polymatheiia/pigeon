package dev.polymatheiia.pigeon

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * What the app may rely on from an engine, as it says it in JSON. The scenarios are the ones of
 * `engine/mobile/contract_test.go` (same names, same data), which run on the real Session over a fake network; here
 * they run on [FakeEngineApi], so the screens tested against the fake meet what the engine does. The real library
 * cannot hold a Messenger chat on a device (it needs a login), so a scenario that needs one runs only there; the
 * ones that do not ([OrganiseContract]) run on the real library too. Change a scenario in both places together.
 */
abstract class OrganiseContract {
    /** The engine, and a function that gives its events. */
    abstract fun open(listener: (String) -> Unit): EngineApi

    /** The time the engine believes it is, and a way to let some pass. */
    abstract fun now(engine: EngineApi): Long
    abstract fun advance(engine: EngineApi, ms: Long)

    private val engines = mutableListOf<EngineApi>()
    protected val events = java.util.concurrent.CopyOnWriteArrayList<String>()

    @After fun closeEngines() = engines.forEach { it.close() }

    protected fun engine(): EngineApi = open { events += it }.also { engines += it }

    protected fun count(type: String) = events.count { JSONObject(it).getString("type") == type }

    private fun state(engine: EngineApi) = JSONObject(engine.organiseState())
    private fun objects(array: JSONArray) = (0 until array.length()).map { array.getJSONObject(it) }

    @Test
    fun pinsAndSnoozes() {
        val engine = engine()
        val now = now(engine)
        assertEquals("""{"pinned":[],"snoozed":[]}""", state(engine).toString())

        val organised = count("organise")
        engine.pin("telegram", "t1", true)
        engine.pin("telegram", "t1", true)
        engine.pin("whatsapp1", "w1", true)
        assertEquals(listOf("telegram/t1", "whatsapp1/w1"), objects(state(engine).getJSONArray("pinned")).map { it.getString("network") + "/" + it.getString("chatID") })
        assertTrue("pinning says so", count("organise") > organised)
        engine.pin("telegram", "t1", false)
        engine.pin("telegram", "t1", false)
        assertEquals(listOf("whatsapp1/w1"), objects(state(engine).getJSONArray("pinned")).map { it.getString("network") + "/" + it.getString("chatID") })

        assertThrows(Exception::class.java) { engine.snooze("telegram", "t1", now - 1000) }
        val snoozeEvents = count("organise")
        engine.snooze("telegram", "t1", now + 3_600_000)
        assertTrue("snoozing says so", count("organise") > snoozeEvents)
        val snoozed = objects(state(engine).getJSONArray("snoozed")).single()
        assertEquals("telegram", snoozed.getString("network"))
        assertEquals("t1", snoozed.getString("chatID"))
        assertEquals(now + 3_600_000, snoozed.getLong("untilMS"))
        assertFalse(snoozed.getBoolean("woken"))
        engine.snooze("telegram", "t1", now + 7_200_000)
        assertEquals(now + 7_200_000, objects(state(engine).getJSONArray("snoozed")).single().getLong("untilMS"))
        assertEquals(now + 7_200_000, engine.nextDueMS())
        engine.unsnooze("telegram", "t1")
        engine.unsnooze("telegram", "t1")
        assertEquals(0, state(engine).getJSONArray("snoozed").length())
    }

    @Test
    fun aSnoozeThatEndedWakesOnceAndIsRemindedOnce() {
        val engine = engine()
        engine.snooze("telegram", "t1", now(engine) + 300)
        assertEquals("not yet", 0, JSONArray(engine.dueReminders()).length())
        advance(engine, 450)
        val due = JSONArray(engine.dueReminders())
        assertEquals(1, due.length())
        assertEquals("telegram", due.getJSONObject(0).getString("network"))
        assertEquals("t1", due.getJSONObject(0).getString("chatID"))
        assertTrue(objects(state(engine).getJSONArray("snoozed")).single().getBoolean("woken"))
        assertEquals("asking again does not forget it", 1, JSONArray(engine.dueReminders()).length())
        engine.reminded("telegram", "t1")
        assertEquals(0, JSONArray(engine.dueReminders()).length())
        assertEquals("a woken snooze is not waiting", 0, engine.nextDueMS())
    }
}

class FakeOrganiseContractTest : OrganiseContract() {
    override fun open(listener: (String) -> Unit): EngineApi = FakeEngineApi().also { it.listener = listener }
    override fun now(engine: EngineApi) = (engine as FakeEngineApi).nowMS
    override fun advance(engine: EngineApi, ms: Long) {
        (engine as FakeEngineApi).nowMS += ms
    }
}

class RealOrganiseContractTest : OrganiseContract() {
    private val dir = File(context.cacheDir, "organise-contract-" + System.nanoTime())

    override fun open(listener: (String) -> Unit): EngineApi = openRealEngine(dir.apply { deleteRecursively() }, ByteArray(32) { it.toByte() }, ByteArray(32) { it.toByte() }, listener)
    override fun now(engine: EngineApi) = System.currentTimeMillis()
    override fun advance(engine: EngineApi, ms: Long) = Thread.sleep(ms)

    @After fun clean() {
        dir.deleteRecursively()
    }
}

/** A world to run the chat scenarios in: an engine with chats, and the means to fill them. */
interface ChatWorld {
    val engine: EngineApi
    val events: List<JSONObject>

    /** The most messages one read gives. */
    val pageSize: Int

    /** Adds a one-to-one chat of this name and returns its ID. */
    fun chat(name: String, request: Boolean = false): String

    /** A message from someone else, or the owner's own, stamped at atMS. An incoming one makes the chat unread. */
    fun say(chat: String, label: String, body: String, atMS: Long, fromMe: Boolean = false)

    /** What the network was handed to send, in order. */
    fun sent(): List<String>
    fun now(): Long
    fun advance(ms: Long)

    /** Brings a warning about the login, as the network does. */
    fun stop()
}

abstract class ChatContract {
    abstract fun world(): ChatWorld

    private fun ChatWorld.count(type: String) = events.count { it.getString("type") == type }
    private fun ChatWorld.page(chat: String, beforeMS: Long = 0, beforeID: String = ""): List<JSONObject> =
        JSONArray(engine.messages(chat, beforeMS, beforeID)).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
    private fun List<JSONObject>.bodies() = map { it.getString("body") }
    private fun ChatWorld.chatState(chat: String) = JSONArray(engine.chats()).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.single { it.getString("id") == chat }
    private fun ChatWorld.search(query: String) = JSONArray(engine.searchAll(query)).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }

    private fun ChatWorld.walk(chat: String): List<JSONObject> {
        var out = emptyList<JSONObject>()
        var beforeMS = 0L
        var beforeID = ""
        while (true) {
            val page = page(chat, beforeMS, beforeID)
            if (page.isEmpty()) return out
            out = page + out
            beforeMS = page[0].getLong("timestampMS")
            beforeID = page[0].getString("id")
        }
    }

    @Test
    fun messagesAreOldestFirstAndEmptyForAnUnknownChat() {
        val w = world()
        val chat = w.chat("anna")
        w.say(chat, "a", "first", 1_000)
        w.say(chat, "c", "third", 3_000, fromMe = true)
        w.say(chat, "b", "second", 2_000)
        val list = w.walk(chat)
        assertEquals(listOf("first", "second", "third"), list.bodies())
        assertEquals(1_000, list[0].getLong("timestampMS"))
        assertEquals(chat, list[0].getString("chatID"))
        assertEquals(listOf(false, false, true), list.map { it.getBoolean("fromMe") })
        for (key in listOf("id", "senderID", "senderName", "status", "body", "timestampMS", "fromMe", "chatID")) assertTrue(key, list[0].has(key))
        assertEquals("[]", w.engine.messages("!nothing:local", 0, ""))
    }

    @Test
    fun aCursorTakesWhatIsOlderByTimeThenID() {
        val w = world()
        val chat = w.chat("anna")
        // The three stamped alike arrive in the wrong order: the engine puts them in the order of their IDs.
        w.say(chat, "a", "one", 1_000)
        w.say(chat, "d", "four", 2_000)
        w.say(chat, "c", "three", 2_000)
        w.say(chat, "b", "two", 2_000)
        w.say(chat, "e", "five", 3_000)
        val all = w.page(chat)
        val whole = if (w.pageSize >= 5) all else w.walk(chat)
        assertEquals(5, whole.size)
        for (i in 1 until whole.size) {
            val a = whole[i - 1]
            val b = whole[i]
            assertTrue("order at $i", a.getLong("timestampMS") < b.getLong("timestampMS") ||
                (a.getLong("timestampMS") == b.getLong("timestampMS") && a.getString("id") < b.getString("id")))
        }
        // A cursor with an ID is exclusive: what is before that message in that order, as far as a page goes.
        whole.forEachIndexed { i, m ->
            val got = w.page(chat, m.getLong("timestampMS"), m.getString("id"))
            assertEquals("cursor at ${m.getString("body")}", whole.take(i).takeLast(w.pageSize).bodies(), got.bodies())
        }
        // Without an ID, everything strictly older than the time.
        assertEquals(whole.filter { it.getLong("timestampMS") < 2_000 }.takeLast(w.pageSize).bodies(), w.page(chat, 2_000).bodies())
        assertEquals(whole.filter { it.getLong("timestampMS") < 3_000 }.takeLast(w.pageSize).bodies(), w.page(chat, 3_000).bodies())
        assertEquals(emptyList<String>(), w.page(chat, 1_000).bodies())
        // A zero time is the newest page whatever ID comes with it.
        assertEquals(whole.takeLast(w.pageSize).bodies(), w.page(chat, 0, whole[2].getString("id")).bodies())
    }

    @Test
    fun aPageIsTheNewestBeforeTheCursorAndWalkingBackSkipsNone() {
        val w = world()
        val chat = w.chat("anna")
        val total = w.pageSize + 5
        // Pairs stamped alike, so some page boundary falls between two of one millisecond.
        for (i in 0 until total) w.say(chat, "m%02d".format(i), "msg %02d".format(i), 10_000L + (i / 2) * 1000)
        val first = w.page(chat)
        assertEquals(w.pageSize, first.size)
        assertEquals("the newest page ends with the newest", "msg %02d".format(total - 1), first.last().getString("body"))
        val walked = w.walk(chat)
        assertEquals(total, walked.size)
        assertEquals((0 until total).map { "msg %02d".format(it) }, walked.bodies().sorted())
    }

    @Test
    fun sendKeepsTheMessageAsSentAndReturnsItsID() {
        val w = world()
        val chat = w.chat("anna")
        w.say(chat, "a", "hello", 1_000)
        val id = w.engine.send(chat, "yo")
        val last = w.page(chat).last()
        assertEquals(id, last.getString("id"))
        assertEquals("yo", last.getString("body"))
        assertTrue(last.getBoolean("fromMe"))
        assertEquals("sent", last.getString("status"))
        assertEquals("yo", w.chatState(chat).getString("preview"))
        // A chat of a kind nobody told is not called encrypted.
        assertFalse(w.chatState(chat).getBoolean("encrypted"))
        assertThrows(Exception::class.java) { w.engine.send("!nothing:local", "x") }
    }

    @Test
    fun markReadClearsUnreadAndSaysSoOnce() {
        val w = world()
        val chat = w.chat("anna")
        w.say(chat, "a", "hello", 1_000)
        assertTrue(w.chatState(chat).getBoolean("unread"))
        val before = w.count("read")
        w.engine.markRead(chat)
        assertFalse(w.chatState(chat).getBoolean("unread"))
        assertEquals(before + 1, w.count("read"))
        w.engine.markRead(chat)
        assertEquals("nothing changed, nothing said", before + 1, w.count("read"))
        assertThrows(Exception::class.java) { w.engine.markRead("!nothing:local") }
    }

    @Test
    fun searchFindsChatsByNameAndMessagesByTextNewestFirst() {
        val w = world()
        val hello = w.chat("hello anna")
        val bob = w.chat("bob")
        val request = w.chat("hello stranger", request = true)
        w.say(bob, "b1", "Hello there", 5_000)
        w.say(bob, "b2", "Caf\u00e9 au lait", 1_500)
        w.say(hello, "a1", "see you", 2_000, fromMe = true)
        w.say(request, "r1", "hello hello", 9_000)
        val hits = w.search("HELLO")
        // Newest first; the request chat and its message are not searched.
        assertEquals(2, hits.size)
        assertEquals("message", hits[0].getString("kind"))
        assertEquals(bob, hits[0].getString("chatID"))
        assertEquals("Hello there", hits[0].getString("text"))
        assertEquals(5_000, hits[0].getLong("timestampMS"))
        assertFalse(hits[0].getBoolean("fromMe"))
        assertEquals("chat", hits[1].getString("kind"))
        assertEquals(hello, hits[1].getString("chatID"))
        assertEquals("hello anna", hits[1].getString("chatName"))
        assertEquals("", hits[1].getString("messageID"))
        for (key in listOf("kind", "chatID", "chatName", "isGroup", "messageID", "text", "timestampMS", "fromMe")) assertTrue(key, hits[0].has(key))
        assertFalse(hits.any { it.getString("chatID") == request })
        // Words start with the term; a term in the middle of a word is no match; every term must match.
        assertEquals(1, w.search("the").size)
        assertEquals(0, w.search("ere").size)
        assertEquals(1, w.search("hello there").size)
        assertEquals(0, w.search("hello zzz").size)
        assertEquals("accents do not matter", 1, w.search("CAFE").size)
        assertEquals(1, w.search("caf\u00e9").size)
        assertEquals("[]", w.engine.searchAll("   "))
        assertEquals("[]", w.engine.searchAll(""))
        assertEquals("[]", w.engine.searchAll("zzz"))
    }

    @Test
    fun scheduledMessagesKeepTheEnginesRules() {
        val w = world()
        val chat = w.chat("anna")
        val request = w.chat("stranger", request = true)
        val at = w.now() + 3_600_000
        fun list() = JSONArray(w.engine.scheduledMessages()).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }

        assertThrows("empty", Exception::class.java) { w.engine.schedule(chat, "  ", at) }
        assertThrows("past", Exception::class.java) { w.engine.schedule(chat, "x", w.now() - 60_000) }
        assertThrows("unknown chat", Exception::class.java) { w.engine.schedule("!nothing:local", "x", at) }
        assertThrows("a request", Exception::class.java) { w.engine.schedule(request, "x", at) }
        assertEquals(0, list().size)

        val later = JSONObject(w.engine.schedule(chat, "later", at + 5000))
        val sooner = JSONObject(w.engine.schedule(chat, "sooner", at))
        for (key in listOf("id", "network", "chatID", "body", "sendAtMS", "state", "detail")) assertTrue(key, later.has(key))
        assertEquals("scheduled", later.getString("state"))
        assertEquals(chat, later.getString("chatID"))
        assertEquals("soonest first", listOf("sooner", "later"), list().bodies())
        assertEquals(at, w.engine.nextDueMS())

        val events = w.count("scheduled")
        w.engine.editScheduled(later.getString("id"), "edited")
        assertThrows(Exception::class.java) { w.engine.editScheduled(later.getString("id"), " ") }
        assertThrows(Exception::class.java) { w.engine.editScheduled("nope", "x") }
        w.engine.moveScheduled(later.getString("id"), at - 1000)
        assertThrows(Exception::class.java) { w.engine.moveScheduled(later.getString("id"), w.now() - 60_000) }
        assertThrows(Exception::class.java) { w.engine.moveScheduled("nope", at) }
        assertEquals(listOf("edited", "sooner"), list().bodies())
        assertTrue(w.count("scheduled") > events)

        w.engine.cancelScheduled(sooner.getString("id"))
        assertThrows(Exception::class.java) { w.engine.cancelScheduled(sooner.getString("id")) }
        assertEquals(listOf("edited"), list().bodies())

        // Sending now puts the message in the chat, once, and the scheduled one is gone.
        val id = w.engine.sendScheduledNow(later.getString("id"))
        assertEquals(0, list().size)
        val last = w.page(chat).last()
        assertEquals(id, last.getString("id"))
        assertEquals("edited", last.getString("body"))
        assertThrows(Exception::class.java) { w.engine.sendScheduledNow(later.getString("id")) }
        assertEquals(listOf("edited"), w.sent())
    }

    @Test
    fun runDueSendsWhatIsDueAndOnlyThat() {
        val w = world()
        val chat = w.chat("anna")
        w.engine.schedule(chat, "due", w.now() + 300)
        w.engine.schedule(chat, "not yet", w.now() + 3_600_000)
        w.engine.runDue()
        assertEquals(emptyList<String>(), w.sent())
        w.advance(450)
        w.engine.runDue()
        w.engine.runDue()
        assertEquals(listOf("due"), w.sent())
        assertEquals(listOf("not yet"), JSONArray(w.engine.scheduledMessages()).let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("body") } })
        assertEquals("due", w.page(chat).last().getString("body"))
    }

    @Test
    fun logOutAfterAStopAsksTheNetworkNothing() {
        val w = world()
        w.chat("anna")
        w.stop()
        assertFalse(w.engine.logOut(LOG_OUT))
        assertEquals("", w.engine.halted())
        assertEquals(1, w.events.count(::saysLoggedOut))
    }

    @Test
    fun logOutTakesTheChatsAndWhatWasOrganisedForThem() {
        val w = world()
        val chat = w.chat("anna")
        w.say(chat, "a", "hello", 1_000)
        w.engine.pin("messenger", chat, true)
        w.engine.pin("telegram", "t1", true)
        w.engine.snooze("messenger", chat, w.now() + 3_600_000)
        w.engine.schedule(chat, "later", w.now() + 3_600_000)
        fun pinned() = JSONObject(w.engine.organiseState()).getJSONArray("pinned")
            .let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("network") } }

        assertThrows(Exception::class.java) { w.engine.logOut("yes") }
        assertEquals(1, w.page(chat).size)
        assertEquals(2, pinned().size)

        assertTrue(w.engine.logOut(LOG_OUT))
        assertEquals("[]", w.engine.chats())
        assertEquals(listOf("telegram"), pinned())
        assertEquals(0, JSONObject(w.engine.organiseState()).getJSONArray("snoozed").length())
        assertEquals("[]", w.engine.scheduledMessages())
    }

    @Test
    fun logInAgainRefusesARunningLogin() {
        val w = world()
        w.chat("anna")
        assertThrows(Exception::class.java) { w.engine.logInAgain(CHECKED_ACCOUNT, "facebook") }
    }
}

private fun saysLoggedOut(event: JSONObject) = event.getString("type") == "state" && event.getString("status") == "logged-out"

/** The account's end and its stops, which need no login: the same scenarios run on the fake and on the real library. */
abstract class AccountContract {
    /** An engine without a login, stopped for [stopped] if one is given. */
    abstract fun open(stopped: String, listener: (String) -> Unit): EngineApi

    private val engines = mutableListOf<EngineApi>()
    private val events = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()

    @After fun closeEngines() = engines.forEach { it.close() }

    private fun engine(stopped: String = ""): EngineApi = open(stopped) { events += JSONObject(it) }
        .also { engines += it; assertEquals(stopped, it.halted()) }

    @Test
    fun logOutNeedsItsConfirmationAndSaysSoOnce() {
        val engine = engine()
        assertThrows(Exception::class.java) { engine.logOut("yes") }
        assertEquals(0, events.count(::saysLoggedOut))
        assertFalse("there was no session to end", engine.logOut(LOG_OUT))
        assertEquals(1, events.count(::saysLoggedOut))
        assertFalse(engine.loggedIn())

        val suspended = engine("suspended")
        assertFalse(suspended.logOut(LOG_OUT))
        assertEquals("a log out ends the stop", "", suspended.halted())
    }

    @Test
    fun resumeNeedsItsConfirmationAndEndsTheStop() {
        val engine = engine("checkpoint")
        assertThrows(Exception::class.java) { engine.resume("yes") }
        assertEquals("checkpoint", engine.halted())
        engine.resume(CHECKED_ACCOUNT)
        assertEquals("", engine.halted())

        val states = events.count { it.getString("type") == "state" }
        assertThrows("also when not stopped", Exception::class.java) { engine.resume("yes") }
        engine.resume(CHECKED_ACCOUNT)
        assertEquals("nothing changed, nothing said", states, events.count { it.getString("type") == "state" })
    }

    @Test
    fun logInAgainOnlyEndsAStopThatALoginCanEnd() {
        val suspended = engine("suspended")
        assertThrows(Exception::class.java) { suspended.logInAgain("yes", "facebook") }
        assertThrows(Exception::class.java) { suspended.logInAgain(CHECKED_ACCOUNT, "facebook") }
        assertEquals("suspended", suspended.halted())

        for (code in listOf("logged-out", "")) {
            val engine = engine(code)
            assertThrows(code, Exception::class.java) { engine.logInAgain("yes", "facebook") }
            assertEquals(code, "cookies", JSONObject(engine.logInAgain(CHECKED_ACCOUNT, "facebook")).getString("type"))
            assertEquals("stopped until the login is accepted", code, engine.halted())
        }
    }
}

class FakeAccountContractTest : AccountContract() {
    override fun open(stopped: String, listener: (String) -> Unit): EngineApi = FakeEngineApi().also {
        it.listener = listener
        it.isLoggedIn = false
        it.haltedCode = stopped
        it.loginSteps.add { """{"type":"cookies"}""" }
    }
}

class RealAccountContractTest : AccountContract() {
    private val dirs = mutableListOf<File>()

    override fun open(stopped: String, listener: (String) -> Unit): EngineApi {
        val dir = File(context.cacheDir, "account-contract-" + System.nanoTime()).apply { mkdirs() }.also { dirs += it }
        // As the engine records a stop.
        if (stopped.isNotEmpty()) File(dir, "halted").writeText(stopped)
        return openRealEngine(dir, ByteArray(32) { it.toByte() }, ByteArray(32) { it.toByte() }, listener)
    }

    @After fun clean() = dirs.forEach { it.deleteRecursively() }
}

class FakeChatContractTest : ChatContract() {
    private val worlds = mutableListOf<FakeChatWorld>()

    @After fun close() = worlds.forEach { it.engine.close() }

    override fun world(): ChatWorld = FakeChatWorld().also { worlds += it }
}

class FakeChatWorld : ChatWorld {
    private val log = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
    val fake = FakeEngineApi().also {
        it.listener = { json -> log += JSONObject(json) }
        // So that only its own refusal keeps a login from starting.
        it.loginSteps.add { """{"type":"cookies"}""" }
    }
    override val engine: EngineApi get() = fake
    override val events: List<JSONObject> get() = log
    override val pageSize get() = fake.pageSize

    override fun chat(name: String, request: Boolean): String = "!$name:fake".also { fake.addChat(it, name, request = request) }

    override fun say(chat: String, label: String, body: String, atMS: Long, fromMe: Boolean) {
        if (fromMe) fake.add(chat, label, body, atMS, fromMe = true, status = "sent") else fake.deliver(chat, label, body, atMS)
    }

    override fun sent() = fake.sent.toList()
    override fun now() = fake.nowMS
    override fun advance(ms: Long) {
        fake.nowMS += ms
    }

    override fun stop() = fake.halt("meta-not-logged-in")
}
