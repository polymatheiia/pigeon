package dev.quemachine.unifiedmessenger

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
}
