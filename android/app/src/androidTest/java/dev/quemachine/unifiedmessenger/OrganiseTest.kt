package dev.quemachine.unifiedmessenger

import java.util.Calendar
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private fun hit(network: String, chat: String, message: String, text: String, at: Long, name: String = "Someone") =
    SearchHit(ChatKey(network, chat), name, false, message, text, at, false)

/** Pin, snooze and search as the inbox merges them, with fakes behind every network. */
class OrganiseTest {
    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "hello there", 1000)
        addChat("c2", "Dan Example")
        add("c2", "m2", "newest", 3000)
    }
    private val other = FakeSource().apply {
        addChat("c1", "Carol Example")
        deliver("c1", "o1", "from elsewhere", 2000)
    }

    @After fun reset() = Engine.reset()

    private fun inbox(): Inbox {
        useFake(fake, other)
        openEngine()
        return Engine.inbox(fake)
    }

    @Test
    fun pinnedRowsComeFirstNewestFirstAmongThemselves() {
        val inbox = inbox()
        inbox.pin(ChatKey("messenger", "c1"), true)
        inbox.pin(ChatKey("fake", "c1"), true)
        val (chats, _) = inbox.chats()
        assertEquals(listOf("Carol Example", "Bob Example", "Dan Example"), chats.map { it.name })
        assertEquals(listOf(true, true, false), chats.map { it.pinned })
    }

    @Test
    fun unpinningPutsItBack() {
        val inbox = inbox()
        inbox.pin(ChatKey("messenger", "c1"), true)
        inbox.pin(ChatKey("messenger", "c1"), false)
        assertEquals(listOf("Dan Example", "Carol Example", "Bob Example"), inbox.chats().first.map { it.name })
    }

    @Test
    fun aSnoozedRowIsMarkedAndAWokenOneGoesToTheTopOnce() {
        val inbox = inbox()
        inbox.snooze(ChatKey("messenger", "c1"), fake.nowMS + 60_000)
        var chats = inbox.chats().first
        assertTrue(chats.first { it.name == "Bob Example" }.snoozed)
        fake.nowMS += 120_000
        fake.dueReminders()
        chats = inbox.chats().first
        val bob = chats.first()
        assertEquals("Bob Example", bob.name)
        assertTrue(bob.woken)
        assertFalse(bob.snoozed)
        inbox.unsnooze(bob.key)
        assertEquals("Dan Example", inbox.chats().first.first().name)
    }

    @Test
    fun aRegistryThatFailsLeavesTheListAsItIs() {
        fake.organiseFailure = "the store is busy"
        val (chats, failures) = inbox().chats()
        assertEquals(3, chats.size)
        assertTrue(chats.none { it.pinned || it.snoozed })
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun aSendEndsTheSnoozeWithNoReminder() {
        val inbox = inbox()
        val key = ChatKey("messenger", "c1")
        inbox.snooze(key, fake.nowMS + 60_000)
        inbox.sent(key)
        assertTrue(fake.snoozes.isEmpty())
        fake.nowMS += 120_000
        assertEquals("[]", fake.dueReminders())
    }

    @Test
    fun aSendToAChatThatIsNotSnoozedAsksNothingOfTheRegistry() {
        val inbox = inbox()
        inbox.sent(ChatKey("messenger", "c2"))
        assertTrue(fake.snoozes.isEmpty())
    }

    @Test
    fun searchMergesNetworksNewestFirstWithTheNetworkOnEach() {
        fake.searchHits = listOf(hit("messenger", "c1", "m1", "the lake house", 1000))
        other.hits = listOf(hit("fake", "c1", "o1", "lake day", 5000), hit("fake", "c1", "o2", "old lake", 100))
        val (hits, failures) = inbox().search("lake")
        assertEquals(listOf("o1", "m1", "o2"), hits.map { it.messageID })
        assertEquals(listOf("fake", "messenger", "fake"), hits.map { it.key.network })
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun aNetworkThatFailsToSearchLeavesTheOthersAndIsNamed() {
        fake.searchHits = listOf(hit("messenger", "c1", "m1", "lake", 1000))
        other.messageSearchError = "the other network is down"
        val (hits, failures) = inbox().search("lake")
        assertEquals(listOf("m1"), hits.map { it.messageID })
        assertEquals(listOf("the other network is down"), failures)
    }

    @Test
    fun aChatHitComesBeforeAMessageOfTheSameMoment() {
        fake.searchHits = listOf(
            hit("messenger", "c1", "m1", "zo trip", 1000, name = "Zoo"),
            SearchHit(ChatKey("messenger", "c1"), "Zoo", true, "", "preview", 1000, false),
        )
        val hits = inbox().search("zo").first
        assertTrue(hits.first().isChat)
    }

    @Test
    fun anEmptyQueryFindsNothing() {
        fake.searchHits = listOf(hit("messenger", "c1", "m1", "lake", 1000))
        assertEquals(emptyList<SearchHit>(), inbox().search("  ").first)
    }

    @Test
    fun snoozeChoicesFollowTheClock() {
        val zone = TimeZone.getTimeZone("Europe/Warsaw")
        fun at(y: Int, m: Int, d: Int, h: Int) =
            Calendar.getInstance(zone).apply { clear(); set(y, m, d, h, 0) }.timeInMillis
        // Wednesday 16 December 2026, 10:00
        val morning = SnoozeTimes.choices(at(2026, Calendar.DECEMBER, 16, 10), zone)
        assertEquals(listOf("Later today", "Tonight", "Tomorrow morning", "Next week"), morning.map { it.label })
        assertEquals(at(2026, Calendar.DECEMBER, 16, 13), morning[0].atMS)
        assertEquals(at(2026, Calendar.DECEMBER, 16, 20), morning[1].atMS)
        assertEquals(at(2026, Calendar.DECEMBER, 17, 8), morning[2].atMS)
        assertEquals(at(2026, Calendar.DECEMBER, 21, 8), morning[3].atMS)
        // 21:30: neither later today nor tonight is left
        val night = SnoozeTimes.choices(at(2026, Calendar.DECEMBER, 16, 21) + 30 * 60_000, zone)
        assertEquals(listOf("Tomorrow morning", "Next week"), night.map { it.label })
        // 19:00: tonight is under two hours away, later today (22:00) is still today
        assertEquals(
            listOf("Later today", "Tomorrow morning", "Next week"),
            SnoozeTimes.choices(at(2026, Calendar.DECEMBER, 16, 19), zone).map { it.label },
        )
        // Monday: next week is a week on, not today
        val monday = SnoozeTimes.choices(at(2026, Calendar.DECEMBER, 14, 7), zone)
        assertEquals(at(2026, Calendar.DECEMBER, 21, 8), monday.last().atMS)
    }
}
