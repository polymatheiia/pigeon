package dev.quemachine.unifiedmessenger

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The inbox reads each network's chats once and keeps them until that network says it changed. */
class InboxSnapshotTest {
    private val a = FakeSource("alpha", "Alpha").apply { addChat("a1", "Ann") }
    private val b = FakeSource("beta", "Beta").apply { addChat("b1", "Bea") }
    private val c = FakeSource("gamma", "Gamma").apply { addChat("c1", "Cy") }
    private var now = 1_000_000L
    private val snapshot = Snapshot(maxAgeMS = 60_000, clock = { now })
    private val inbox get() = Inbox(listOf(a, b, c), null, snapshot)

    private fun calls() = listOf(a, b, c).map { it.chatsCalls.get() }

    /** What every screen and the notifier do after an event: read the chats. */
    private fun everyoneLooks() {
        inbox.chats()
        inbox.chats()
        inbox.sources.forEach { inbox.chatsOf(it.network) }
    }

    @Test
    fun oneEventCostsTheNetworkThatSentItOneChatsCallAndTheOthersNone() {
        everyoneLooks()
        assertEquals(listOf(1, 1, 1), calls())

        snapshot.changed("beta")
        everyoneLooks()
        everyoneLooks()

        assertEquals(listOf(1, 2, 1), calls())
    }

    @Test
    fun anEventShowsInWhatIsReadAfterIt() {
        assertEquals(listOf("Ann", "Bea", "Cy"), inbox.chats().first.map { it.name }.sorted())
        b.addChat("b2", "Bo")
        snapshot.changed("beta")
        assertEquals(listOf("Ann", "Bea", "Bo", "Cy"), inbox.chats().first.map { it.name }.sorted())
    }

    @Test
    fun aFailureIsNotKeptSoTheNextReadTriesAgain() {
        b.chatsError = "down"
        val (_, failures) = inbox.chats()
        assertEquals(listOf("down"), failures)
        b.chatsError = null
        assertTrue(inbox.chats().first.any { it.name == "Bea" })
        assertEquals(2, b.chatsCalls.get())
    }

    @Test
    fun aMissedEventIsCaughtByTheNextFullRefresh() {
        inbox.chats()
        b.addChat("b2", "Bo") // no event: it was dropped
        now += 59_000
        assertEquals("until the refresh the old chats are shown", 3, inbox.chats().first.size)
        now += 2_000
        assertEquals("after it the dropped event no longer matters", 4, inbox.chats().first.size)
        assertEquals(listOf(2, 2, 2), calls())
    }

    @Test
    fun aChangeWhileTheNetworkIsBeingReadIsNotLostToTheReadThatStarted() {
        var reading = false
        val slow = object : Source by b {
            override fun chats(): List<Chat> {
                val before = b.chats()
                if (reading) {
                    reading = false
                    // The network says something changed after this read has what it has.
                    snapshot.changed("beta")
                    b.addChat("b2", "Bo")
                }
                return before
            }
        }
        val inbox = Inbox(listOf(a, slow, c), null, snapshot)
        reading = true
        assertEquals(3, inbox.chats().first.size)
        assertEquals("the read that raced the event is not kept", 4, inbox.chats().first.size)
    }

    @Test
    fun theEnginePassesTheEventsOfEachNetworkToItsSnapshot() {
        val fake = FakeEngineApi().apply { addChat("m1", "Mia") }
        useFake(fake, a, b)
        openEngine()
        val before = a.chatsCalls.get() to b.chatsCalls.get()

        Engine.inbox(fake).chats()
        Engine.inbox(fake).chats()
        assertEquals(before.first + 1 to before.second + 1, a.chatsCalls.get() to b.chatsCalls.get())

        a.emit(JSONObject().put("type", "chat").put("network", "alpha").put("chatID", "a1").toString())
        eventually {
            Engine.inbox(fake).chats()
            assertEquals(before.first + 2 to before.second + 1, a.chatsCalls.get() to b.chatsCalls.get())
        }
    }

    @Test
    fun aProgressEventLeavesTheCopyAlone() {
        val fake = FakeEngineApi().apply { addChat("m1", "Mia") }
        useFake(fake, a)
        openEngine()
        Engine.inbox(fake).chats()
        val calls = a.chatsCalls.get()
        a.emit(JSONObject().put("type", "progress").put("network", "alpha").put("chatID", "a1").toString())
        // The snapshot is told in the emitting call, so nothing is left to wait for.
        Engine.inbox(fake).chats()
        assertEquals("progress is not a change to the chats", calls, a.chatsCalls.get())
    }

    @Test
    fun aSlowTellDoesNotHoldUpAnEventBeingNoted() {
        val snap = Snapshot()
        snap.chats(a, to = "first")
        val inTell = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val slow = Thread { snap.chats(a, to = "second") { inTell.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) } }
        slow.start()
        try {
            assertTrue(inTell.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val noted = java.util.concurrent.CountDownLatch(1)
            Thread { snap.changed("alpha"); noted.countDown() }.start()
            assertTrue("an event is noted while a tell is running", noted.await(2, java.util.concurrent.TimeUnit.SECONDS))
        } finally {
            release.countDown()
            slow.join()
        }
    }

    // What the engine is told

    private val api = FakeEngineApi()
    private fun toldInbox() = Inbox(listOf(EngineSource.messenger(api), a, b, c), api, snapshot)

    @Test
    fun aNetworkIsToldOfItsChatsOnceForEachReadAndNotAgainFromTheCopy() {
        toldInbox().rows(api)
        toldInbox().rows(api)
        toldInbox().suggestions(api)
        assertEquals(listOf("alpha", "beta", "gamma"), api.told.map { it.first }.sorted())

        snapshot.changed("beta")
        toldInbox().rows(api)
        assertEquals(listOf("alpha", "beta", "beta", "gamma"), api.told.map { it.first }.sorted())
        assertEquals(listOf(ChatKey("beta", "b1")), api.told.last().second)
    }

    @Test
    fun theRowsAreWhatTheNetworksToldAndAFailingNetworkIsToldToHaveNoChats() {
        assertEquals(listOf("Ann", "Bea", "Cy"), toldInbox().rows(api).first.map { it.name }.sorted())

        b.chatsError = "down"
        snapshot.changed("beta")
        val (rows, failures) = toldInbox().rows(api)
        assertEquals(listOf("Ann", "Cy"), rows.map { it.name }.sorted())
        assertEquals(listOf("down"), failures)
        assertEquals("beta" to emptyList<ChatKey>(), api.told.last())
    }

    @Test
    fun aSnapshotNotToldToThisEngineYetTellsItFromTheCopy() {
        Inbox(listOf(a, b, c), null, snapshot).chats()
        val reads = calls()
        toldInbox().rows(api)
        assertEquals("the copy is used", reads, calls())
        assertEquals(listOf("alpha", "beta", "gamma"), api.told.map { it.first }.sorted())
    }

    @Test
    fun rowsAskTheEngineForNoLinkingOfTheirOwn() {
        toldInbox().rows(api)
        assertEquals(emptyList<List<String>>(), api.linkCalls)
        assertTrue("every one-to-one chat has a person", listOf(a, b, c).all { src -> api.personOf(src.network, src.chats().single().key.id) != 0L })
    }

    @Test
    fun theRowsKeepTheOrderTheEngineGaveThem() {
        val engine = FakeEngineApi().apply { addChat("m1", "Mia"); add("m1", "x", "hi", 5000) }
        // An order the inbox would never make by itself: the oldest first, a pinned one last.
        val oddly = object : EngineApi by engine {
            override fun people(): String = JSONArray(JSONArray(engine.people()).let { rows -> (0 until rows.length()).map { rows.get(it) }.reversed() }).toString()
        }
        val inbox = Inbox(listOf(EngineSource.messenger(oddly), a, b, c), oddly, snapshot)
        val names = inbox.rows(oddly).first.map { it.name }
        assertEquals("the newest is last because the engine said so", "Mia", names.last())
        assertEquals(JSONArray(oddly.people()).let { rows -> (0 until rows.length()).map { rows.getJSONObject(it).getString("name") } }, names)
    }
}
