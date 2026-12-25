package dev.polymatheiia.pigeon

import dev.polymatheiia.pigeon.FakeTd.Companion.authState
import dev.polymatheiia.pigeon.FakeTd.Companion.chat
import dev.polymatheiia.pigeon.FakeTd.Companion.file
import dev.polymatheiia.pigeon.FakeTd.Companion.message
import dev.polymatheiia.pigeon.FakeTd.Companion.ok
import dev.polymatheiia.pigeon.FakeTd.Companion.photoContent
import dev.polymatheiia.pigeon.FakeTd.Companion.privateType
import dev.polymatheiia.pigeon.FakeTd.Companion.user
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Two and more Telegram accounts in one app, each with its own scripted TDLib. */
class TelegramAccountsTest {
    private val key = ByteArray(32) { (it * 7 + 1).toByte() }
    private val events = CopyOnWriteArrayList<String>()
    private val fakes = CopyOnWriteArrayList<FakeTd>()
    private val sources = ConcurrentHashMap<String, TelegramSource>()
    private val engine = FakeEngineApi()
    private val slots = Accounts.slots(NetworkKind.TELEGRAM)
    private val me = 42L

    @Before
    fun clean() {
        Engine.reset()
        wipe()
        useFake(engine)
        TelegramAccounts.factory = { _, slot -> { emit -> open(slot).also { it.emit = emit } } }
    }

    @After
    fun close() {
        Engine.reset()
        TelegramAccounts.reset()
        sources.values.forEach { it.shutDown() }
        fakes.forEach { it.close() }
        wipe()
    }

    private fun wipe() {
        for (slot in slots) {
            File(context.filesDir, slot).deleteRecursively()
            File(context.filesDir, "$slot.gone").deleteRecursively()
            File(context.filesDir, "$slot.key").delete()
        }
    }

    private fun dir(slot: String) = Accounts.dir(context, slot)

    private fun fake(script: FakeTd.() -> Unit = {}) = FakeTd {
        scriptReady(me)
        scriptChats(listOf(chat(1, privateType(1), "Alice A")), listOf(user(1, "Alice", "A", contact = true), user(me, "Me")))
        scriptSending(me)
        scriptDownloads()
        on("logOut") {
            update(authState("authorizationStateLoggingOut"))
            update(authState("authorizationStateClosed"))
            ok()
        }
        script()
    }.also { fakes += it }

    /** A source of [slot] over a TDLib of its own, as the app makes one. */
    private fun open(
        slot: String,
        td: FakeTd = fake(),
        transport: TdTransport = td,
        before: (TelegramSession) -> Unit = {},
    ): TelegramSource {
        val session = { TelegramSession(dir(slot), key, { transport }, 12345, "hash-abc", { events += it }) }
        dir(slot).mkdirs()
        File(context.filesDir, "$slot.key").writeText("key")
        val first = session()
        before(first)
        val source = TelegramSource(first, context, newSession = session, onLoggedOut = { Engine.removeLoggedOut(context, it) })
        source.emit = { events += it }
        sources[slot] = source
        tds[slot] = td
        return source
    }

    private val tds = ConcurrentHashMap<String, FakeTd>()

    private fun ready(source: TelegramSource): TelegramSource {
        tds.getValue(source.network).update(authState("authorizationStateReady"))
        eventually { assertEquals(1, source.chats().size) }
        return source
    }

    private fun others() = Engine.others.map { it.network }

    @Test
    fun theSameChatInTwoAccountsStaysApart() {
        val first = ready(open("telegram"))
        Accounts.mark(context, "telegram2")
        val second = ready(open("telegram2"))
        assertEquals(ChatKey("telegram", "1"), first.chats().single().key)
        assertEquals(ChatKey("telegram2", "1"), second.chats().single().key)

        events.clear()
        tds.getValue("telegram2").update(obj("updateNewMessage", "message" to message(1, 9, "only here", from = 1)))
        eventually { assertTrue(events.map(::parseEvent).any { it.type == "message" }) }
        settle(tds.getValue("telegram2"), second)
        assertEquals(setOf("telegram2"), events.map(::parseEvent).map { it.key.network }.toSet())
    }

    @Test
    fun eachAccountSchedulesItsOwn() {
        val at = System.currentTimeMillis() + 3_600_000
        val first = ready(open("telegram"))
        val second = ready(open("telegram2"))
        val m = second.schedule("1", "later", at)
        assertEquals(ChatKey("telegram2", "1"), m.key)
        assertTrue(tds.getValue("telegram").requests("sendMessage").isEmpty())
        assertEquals(1, tds.getValue("telegram2").requests("sendMessage").size)
        assertEquals(emptyList<ScheduledMessage>(), first.scheduled())
    }

    @Test
    fun filesAreKeptPerAccountAndTheRoomIsShared() {
        val room = { source: TelegramSource ->
            val td = tds.getValue(source.network)
            td.landing = { id -> File(dir(source.network), "files/f$id").apply { parentFile!!.mkdirs(); writeText("x") }.path }
            td.history[1] = listOf(message(1, 5, "", from = 1, content = photoContent(file(7))))
            val path = source.fetch(tgMessageID(1, 5))
            assertTrue(path, path.startsWith(File(dir(source.network), "media").path + "/"))
            eventually { assertEquals(1, td.requests("optimizeStorage").size) }
            td.requests("optimizeStorage").single().getLong("size")
        }
        val alone = room(ready(open("telegram")))
        Accounts.mark(context, "telegram2")
        Accounts.mark(context, "telegram3")
        val shared = room(ready(open("telegram2")))
        assertEquals(alone / 3, shared)
    }

    @Test
    fun anAccountIsNamedWhenThereAreSeveral() {
        val first = ready(open("telegram"))
        assertEquals("Telegram", first.label)
        Accounts.mark(context, "telegram2")
        val second = open("telegram2")
        assertEquals("Telegram 2", second.label)
        ready(second)
        eventually { assertEquals("Telegram 2 Me", second.label) }
        eventually { assertEquals("Telegram 1 Me", first.label) }
    }

    @Test
    fun addingAndRemovingAnAccountChangesTheLabels() {
        Engine.extraSources = listOf { emit -> open("telegram").also { it.emit = emit } }
        Engine.api(context)
        val first = sources.getValue("telegram")
        assertEquals("Telegram", first.label)
        Engine.addTelegram(context, "telegram2")
        assertEquals("Telegram", Accounts.name("telegram"))
        assertEquals("Telegram 2", sources.getValue("telegram2").label)
        Engine.removeTelegram(context, "telegram2")
        assertEquals("Telegram", first.label)
    }

    @Test
    fun anAccountThatIsGoneBeforeItsSourceIsMadeIsRemoved() {
        Accounts.mark(context, "telegram2")
        File(dir("telegram2"), "leaving").writeText("")
        TelegramAccounts.factory = { _, slot ->
            { emit ->
                val td = fake()
                open(slot, td) { session ->
                    td.update(authState("authorizationStateWaitPhoneNumber"))
                    eventually { assertTrue(session.auth.gone) }
                }.also { it.emit = emit }
            }
        }
        Engine.addTelegram(context, "telegram2")
        eventually { assertFalse(Accounts.isAdded(context, "telegram2")) }
        assertEquals(emptyList<String>(), others())
    }

    @Test
    fun aSlowCloseHoldsNothingButItsOwnSlot() {
        val closing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val td = fake()
        val slow = object : TdTransport by td {
            override fun close() {
                closing.countDown()
                release.await(20, TimeUnit.SECONDS)
                td.close()
            }
        }
        var opened = 0
        TelegramAccounts.factory = { _, slot ->
            { emit -> (if (opened++ == 0) open(slot, td, slow) else open(slot)).also { it.emit = emit } }
        }
        Engine.addTelegram(context, "telegram2")
        val api = Engine.api(context)
        val removal = thread { Engine.removeTelegram(context, "telegram2") }
        assertTrue(closing.await(5, TimeUnit.SECONDS))

        val read = thread { Engine.inbox(api) }
        read.join(3_000)
        assertFalse("another network's read waits for Telegram", read.isAlive)

        val again = thread { Engine.addTelegram(context, "telegram2") }
        again.join(500)
        assertTrue("opened while its directory is being removed", again.isAlive)

        release.countDown()
        removal.join(5_000)
        again.join(5_000)
        assertFalse(removal.isAlive || again.isAlive)
        assertEquals(listOf("telegram2"), others())
        assertTrue(Accounts.isAdded(context, "telegram2"))
        assertTrue(File(context.filesDir, "telegram2.key").exists())
    }

    @Test
    fun anAddedAccountIsOpenedWhileTheAppRuns() {
        Engine.addTelegram(context, "telegram2")
        Engine.addTelegram(context, "telegram2")
        assertEquals(listOf("telegram2"), others())
        assertTrue(Accounts.isAdded(context, "telegram2"))
        assertEquals(1, fakes.size)
        assertThrows(IllegalArgumentException::class.java) { Engine.addTelegram(context, "telegram") }
        assertThrows(IllegalArgumentException::class.java) { Engine.addTelegram(context, "whatsapp1") }
    }

    @Test
    fun theAddedAccountsAreOpenedAtStart() {
        Accounts.mark(context, "telegram3")
        // Left by a removal that was cut short.
        dir("telegram4").mkdirs()
        File(context.filesDir, "telegram4.key").writeText("key")
        val made = telegramExtraSources(context).map { make -> make {} }
        assertEquals(listOf("telegram3"), made.map { it.network })
        assertFalse(dir("telegram4").exists())
        assertFalse(File(context.filesDir, "telegram4.key").exists())
    }

    @Test
    fun loggingOutAnExtraAccountRemovesItAndLeavesTheOthers() {
        Engine.extraSources = listOf { emit -> open("telegram").also { it.emit = emit } }
        Engine.addTelegram(context, "telegram2")
        val second = ready(sources.getValue("telegram2"))
        val first = ready(sources.getValue("telegram"))
        second.session.logOut()
        eventually { assertEquals(listOf("telegram2"), engine.forgotten) }
        assertEquals(listOf("telegram"), others())
        assertFalse(Accounts.isAdded(context, "telegram2"))
        assertFalse(dir("telegram2").exists())
        assertFalse(File(context.filesDir, "telegram2.key").exists())
        assertEquals(TgAuth.READY, first.session.auth.auth)
        assertEquals(1, first.chats().size)
    }

    @Test
    fun loggingOutTheFirstAccountKeepsIt() {
        Engine.extraSources = listOf { emit -> open("telegram").also { it.emit = emit } }
        Engine.addTelegram(context, "telegram2")
        val first = ready(sources.getValue("telegram"))
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val typed = Slot.Chat(ChatKey("telegram", "1"))
        instrumentation.runOnMainSync { Drafts.failed(typed, Drafts.Draft("unsent", null, null, null)) }
        Engine.inbox(engine).chats()
        first.session.logOut()
        eventually { assertEquals(listOf("telegram"), engine.forgotten) }
        engineIdle()
        assertEquals(listOf("telegram", "telegram2"), others())
        assertTrue(dir("telegram").exists())
        // A read afterwards tells the engine of none of the old chats.
        assertEquals(emptyList<Chat>(), Engine.inbox(engine).chats().first.filter { it.key.network == "telegram" })
        val givenBack = mutableListOf<String>()
        instrumentation.runOnMainSync {
            Drafts.attach(typed, object : Drafts.Screen {
                override fun giveBack(draft: Drafts.Draft) { givenBack += draft.text }
            })
        }
        assertEquals(emptyList<String>(), givenBack)
    }

    /** The app stopped before Telegram said the log out was done: its session never ends, it asks for a number. */
    @Test
    fun aFirstAccountsLogOutThatEndsAtALaterStartKeepsNothing() {
        dir("telegram").mkdirs()
        val left = listOf("leaving", "accepted", "wrote", "outbox/photo.jpg").map { File(dir("telegram"), it) }
        for (file in left) file.apply { parentFile!!.mkdirs() }.writeText("1\n")
        Engine.extraSources = listOf { emit ->
            val td = fake()
            open("telegram", td) { session ->
                td.update(authState("authorizationStateWaitPhoneNumber"))
                eventually { assertTrue(session.auth.gone) }
            }.also { it.emit = emit }
        }
        Engine.api(context)
        eventually { assertEquals(listOf("telegram"), engine.forgotten) }
        assertEquals(emptyList<File>(), left.drop(1).filter { it.exists() })
        assertEquals(listOf("telegram"), others())
    }

    @Test
    fun anAccountNeverLoggedInCanBeRemoved() {
        Engine.addTelegram(context, "telegram2")
        val source = sources.getValue("telegram2")
        Engine.removeTelegram(context, "telegram2")
        assertTrue(source.session.isClosed)
        assertEquals(emptyList<String>(), others())
        assertFalse(dir("telegram2").exists())
        assertEquals(listOf("telegram2"), engine.forgotten)
        assertThrows(IllegalArgumentException::class.java) { Engine.removeTelegram(context, "telegram") }
    }

    @Test
    fun removingALoggedInAccountLogsItOutFirst() {
        Engine.addTelegram(context, "telegram2")
        ready(sources.getValue("telegram2"))
        Engine.removeTelegram(context, "telegram2")
        eventually { assertFalse(Accounts.isAdded(context, "telegram2")) }
        assertEquals(1, tds.getValue("telegram2").requests("logOut").size)
    }

    @Test
    fun aLogOutThatWasCutShortEndsTheAccountAtTheNextStart() {
        Accounts.mark(context, "telegram2")
        // The app stopped after the log out: a new TDLib client asks for a phone number.
        File(dir("telegram2"), "leaving").writeText("")
        Engine.addTelegram(context, "telegram2")
        tds.getValue("telegram2").update(authState("authorizationStateWaitPhoneNumber"))
        eventually { assertFalse(Accounts.isAdded(context, "telegram2")) }
    }

    /** One receive for every client, as TDLib's JSON interface has it. */
    private class OneReceive {
        val out = LinkedBlockingQueue<String>()
        val hub = TdHub(receive = { out.poll(20, TimeUnit.MILLISECONDS) })

        inner class Client(val id: Int) : TdWire {
            val got = LinkedBlockingQueue<String>()
            override var receiver: (String) -> Unit = { got.put(it) }
            override fun send(json: String) {}
            override fun close() {}

            init {
                hub.add(id, this)
            }

            fun say(type: String) = out.put(JSONObject().put("@type", type).put("@client_id", id).toString())

            fun closes() = out.put(
                JSONObject().put("@type", "updateAuthorizationState").put("@client_id", id)
                    .put("authorization_state", JSONObject().put("@type", "authorizationStateClosed")).toString(),
            )

            fun next(): String? = got.poll(5, TimeUnit.SECONDS)?.let { JSONObject(it).getString("@type") }
        }
    }

    @Test
    fun oneReceiverHandsOutByClientAndOneClosesWhileTheOtherGoesOn() {
        val tdlib = OneReceive()
        val a = tdlib.Client(1)
        val b = tdlib.Client(2)
        b.say("forB")
        a.say("forA")
        assertEquals("forA", a.next())
        assertEquals("forB", b.next())

        a.closes()
        assertTrue("TDLib said it closed", tdlib.hub.awaitClosed(1, 5_000))
        b.say("stillB")
        assertEquals("stillB", b.next())

        // Restarted: TDLib numbers a new client anew.
        val again = tdlib.Client(3)
        again.say("forAgain")
        assertEquals("forAgain", again.next())
        b.closes()
        again.closes()
        assertTrue(tdlib.hub.awaitClosed(2, 5_000))
        assertTrue(tdlib.hub.awaitClosed(3, 5_000))
    }

    @Test
    fun aClientIsStartedByItsFirstRequest() {
        val sent = CopyOnWriteArrayList<String>()
        val wire = object : TdWire {
            override var receiver: (String) -> Unit = {}
            override fun send(json: String) {
                sent += JSONObject(json).getString("@type")
            }
            override fun close() {}
        }
        val session = TelegramSession(dir("telegram5"), key, { JsonTransport(wire) }, 12345, "hash-abc", {})
        assertEquals(listOf("getOption"), sent.toList())
        assertNotNull(session)
        session.close()
    }
}
