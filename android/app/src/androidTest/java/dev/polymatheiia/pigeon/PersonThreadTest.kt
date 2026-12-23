package dev.polymatheiia.pigeon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A person's thread over several chats of one network, each with its own message numbers. */
class PersonThreadTest {
    private val a = ChatKey("fake", "a")
    private val b = ChatKey("fake", "b")

    private fun twoChats(pageLimit: Int = Int.MAX_VALUE): Pair<FakeSource, Inbox> {
        val source = FakeSource()
        source.addChat("a", "Anna")
        source.addChat("b", "Anna")
        source.pageLimit = pageLimit
        return source to Inbox(listOf(source))
    }

    @Test
    fun eachChatPagesFromItsOwnMessageNotAnotherChats() {
        val (source, inbox) = twoChats()
        source.addStored("a", "a1", "one", 10)
        source.addStored("b", "b2", "two", 20)
        source.addStored("a", "a3", "three", 30)
        source.addStored("b", "b4", "four", 40)

        // The oldest shown message is b4: chat a has no message of that number.
        val shown = listOf(Message("b4", "Carol", "four", "", 40, false, chat = b))
        val older = ChatThread(listOf(a, b)).before(inbox, shown)
        assertEquals(listOf("a1", "b2", "a3"), older.messages.map { it.id })
    }

    @Test
    fun aPageIsNeverCutInsideAChatThatHasMoreStored() {
        val (source, inbox) = twoChats(pageLimit = 2)
        for ((id, ms) in listOf("a1" to 10L, "a3" to 30L, "a5" to 50L)) source.addStored("a", id, id, ms)
        for ((id, ms) in listOf("b2" to 20L, "b4" to 40L, "b6" to 60L)) source.addStored("b", id, id, ms)

        // Each chat gives its newest two; b4 is the oldest that has more behind it and the newest of those, so
        // nothing older than it is let through: a1 and b2 belong to the next page.
        val first = ChatThread(listOf(a, b)).newest(inbox)
        assertEquals(listOf("b4", "a5", "b6"), first.messages.map { it.id })
        assertTrue(first.behind.isEmpty())

        val second = ChatThread(listOf(a, b)).before(inbox, first.messages)
        assertEquals(listOf("a1", "b2", "a3"), second.messages.map { it.id })
    }

    @Test
    fun aChatWithNothingShownIsReadFromTheMillisecondTheThreadStartsAt() {
        val (source, inbox) = twoChats()
        source.addStored("a", "z7", "seven", 20)
        // Chat b has messages stamped in the very millisecond of the oldest shown message, and numbered like
        // it in no way: the first is before it in the thread, the second after.
        source.addStored("b", "b0", "zero", 10)
        source.addStored("b", "b1", "one", 20)
        source.addStored("b", "zz", "late", 20)
        val shown = listOf(Message("z7", "Carol", "seven", "", 20, false, chat = a))
        val older = ChatThread(listOf(a, b)).apply { atStart.addAll(listOf(a, b)) }.before(inbox, shown)
        assertEquals(listOf("b0", "b1"), older.messages.map { it.id })
    }

    @Test
    fun aMessageOfTheSameMillisecondAsTheOldestShownIsStillReached() {
        val (source, inbox) = twoChats()
        source.addStored("a", "a3", "three", 20)
        source.addStored("a", "a7", "seven", 20)
        val shown = listOf(Message("a7", "Carol", "seven", "", 20, false, chat = a))
        assertEquals(listOf("a3"), ChatThread(listOf(a)).before(inbox, shown).messages.map { it.id })
    }

    @Test
    fun aChatWithNothingOlderThatMayStillLoadHoldsTheThreadUntilAsked() {
        val (source, inbox) = twoChats()
        source.addStored("a", "a1", "one", 10)
        source.addStored("a", "a3", "three", 30)
        source.addStored("b", "b4", "four", 40)
        val shown = listOf(Message("b4", "Carol", "four", "", 40, false, chat = b))

        // Chat b has nothing before b4 stored, and its network may have more: nothing passes it.
        val held = ChatThread(listOf(a, b)).before(inbox, shown)
        assertTrue(held.messages.isEmpty())
        assertEquals(listOf(b), held.behind)

        // Once the network says it has no more, the thread goes on.
        val free = ChatThread(listOf(a, b)).apply { atStart.addAll(listOf(b)) }.before(inbox, shown)
        assertEquals(listOf("a1", "a3"), free.messages.map { it.id })
        assertTrue(free.behind.isEmpty())
    }

    @Test
    fun backPagesUntilTheThreadReachesTheTimeAsked() {
        val (source, inbox) = twoChats(pageLimit = 2)
        for ((id, ms) in listOf("a1" to 10L, "a3" to 30L, "a5" to 50L)) source.addStored("a", id, id, ms)
        for ((id, ms) in listOf("b2" to 20L, "b4" to 40L, "b6" to 60L)) source.addStored("b", id, id, ms)

        val newest = ChatThread(listOf(a, b)).newest(inbox).messages
        val all = ChatThread(listOf(a, b)).through(inbox, newest, 10)
        assertEquals(listOf("a1", "b2", "a3", "b4", "a5", "b6"), all.map { it.id })
    }

    @Test
    fun theThreadOfOneChatDoesNotStampItsMessagesWithTheChat() {
        val (source, inbox) = twoChats()
        source.addStored("a", "a1", "one", 10)
        assertEquals(listOf(null), ChatThread(listOf(a), stamped = false).newest(inbox).messages.map { it.chat })
        assertEquals(listOf(a), ChatThread(listOf(a)).newest(inbox).messages.map { it.chat })
    }

    @Test
    fun messageNumbersThatClashBetweenChatsAreNotMixedUp() {
        val (source, inbox) = twoChats()
        source.addStored("a", "m1", "one", 10)
        source.addStored("b", "m1", "two", 20)
        source.addStored("b", "m2", "three", 30)
        val shown = listOf(Message("m1", "Carol", "two", "", 20, false, chat = b))
        val older = ChatThread(listOf(a, b)).apply { atStart.add(b) }.before(inbox, shown)
        assertEquals(listOf(a to 10L), older.messages.map { it.chat to it.timestampMS })
    }

    @Test
    fun throughCoversATimeInAThreadOfOneChatToo() {
        val (source, inbox) = twoChats(pageLimit = 2)
        for ((id, ms) in listOf("a1" to 10L, "a3" to 30L, "a5" to 50L, "a7" to 70L, "a9" to 90L)) source.addStored("a", id, id, ms)
        val thread = ChatThread(listOf(a), stamped = false)
        val all = thread.through(inbox, thread.newest(inbox).messages, 30)
        assertEquals(listOf("a3", "a5", "a7", "a9"), all.map { it.id })
    }

    @Test
    fun loadOlderAsksNoNetworkWhileStoredMessagesRemain() {
        val (source, inbox) = twoChats()
        source.addStored("a", "a1", "one", 10)
        source.addStored("a", "a3", "three", 30)
        val shown = listOf(Message("a3", "Carol", "three", "", 30, false))
        val older = ChatThread(listOf(a), stamped = false).loadOlder(inbox, shown)
        assertEquals(listOf("a1"), older.messages.map { it.id })
        assertTrue(source.olderAsked.isEmpty())
        assertFalse(older.atStartOfAll)
    }

    @Test
    fun loadOlderAsksOnlyTheChatThatHoldsTheThreadAndThenGoesOn() {
        val (source, inbox) = twoChats()
        source.addStored("a", "a1", "one", 10)
        source.addStored("b", "b4", "four", 40)
        val shown = listOf(Message("b4", "Carol", "four", "", 40, false, chat = b))
        val older = ChatThread(listOf(a, b)).loadOlder(inbox, shown)
        // Chat a has older messages stored and so is not asked; chat b has none and is.
        assertEquals(listOf("b"), source.olderAsked)
        assertEquals(listOf("a1"), older.messages.map { it.id })
        assertTrue(older.asked)
        // Chat a has not said that it has no more.
        assertFalse(older.atStartOfAll)
    }

    @Test
    fun theThreadIsAtItsStartWhenEveryChatHasSaidSoAndNoChatIsAskedTwice() {
        val (source, inbox) = twoChats()
        source.addStored("a", "a2", "two", 20)
        source.addStored("b", "b4", "four", 40)
        val thread = ChatThread(listOf(a, b))
        val shown = listOf(
            Message("a2", "Carol", "two", "", 20, false, chat = a),
            Message("b4", "Carol", "four", "", 40, false, chat = b),
        )
        val first = thread.loadOlder(inbox, shown)
        assertEquals(emptyList<String>(), first.messages.map { it.id })
        assertTrue(first.atStartOfAll)
        assertEquals(listOf("a", "b"), source.olderAsked.sorted())
        thread.loadOlder(inbox, shown)
        assertEquals(2, source.olderAsked.size)
    }

    @Test
    fun aChatKnownToHaveNothingOlderHasNoOlderMessages() {
        val (source, inbox) = twoChats()
        source.addStored("a", "a1", "one", 10)
        val thread = ChatThread(listOf(a), stamped = false)
        val shown = thread.newest(inbox).messages
        assertTrue("never asked", thread.mayHaveOlder(inbox, shown))
        source.historyEnded += "a"
        assertFalse(thread.mayHaveOlder(inbox, shown))
        assertTrue("the network was asked", source.olderAsked.isEmpty())
    }

    @Test
    fun storedOlderMessagesCountWhateverTheNetworkHas() {
        val (source, inbox) = twoChats(pageLimit = 1)
        for (i in 1..3) source.addStored("a", "a$i", "$i", i * 10L)
        source.historyEnded += "a"
        val thread = ChatThread(listOf(a), stamped = false)
        val newest = thread.newest(inbox).messages
        assertTrue(thread.mayHaveOlder(inbox, newest))
        val first = thread.loadOlder(inbox, newest)
        assertEquals(listOf("a2"), first.messages.map { it.id })
        assertFalse("a1 is still to come", first.atStartOfAll)
        val second = thread.loadOlder(inbox, first.messages + newest)
        assertEquals(listOf("a1"), second.messages.map { it.id })
        assertTrue(second.atStartOfAll)
        assertTrue(source.olderAsked.isEmpty())
    }

    @Test
    fun anEmptyChatWithNothingToLoadDoesNotHoldThePersonsThread() {
        val (source, inbox) = twoChats(pageLimit = 1)
        for (i in 1..2) source.addStored("a", "a$i", "$i", i * 10L)
        source.historyEnded += "b"
        val thread = ChatThread(listOf(a, b))
        val newest = thread.newest(inbox).messages
        assertTrue(thread.mayHaveOlder(inbox, newest))
        assertEquals(listOf("a1"), thread.loadOlder(inbox, newest).messages.map { it.id })
        assertTrue("chat b was asked", source.olderAsked.isEmpty())
    }

    @Test
    fun aChatThatIsNoLongerWithoutOlderMessagesOffersThemAgain() {
        val (source, inbox) = twoChats()
        source.historyEnded += "a"
        val thread = ChatThread(listOf(a), stamped = false)
        assertFalse(thread.mayHaveOlder(inbox, emptyList()))
        source.historyEnded -= "a"
        source.addStored("a", "a1", "one", 10)
        assertTrue(thread.mayHaveOlder(inbox, thread.newest(inbox).messages))
    }

    @Test
    fun aThreadOfOneChatWithNothingShownYetAsksItsNetwork() {
        val (source, inbox) = twoChats()
        val older = ChatThread(listOf(a), stamped = false).loadOlder(inbox, emptyList())
        assertEquals(listOf("a"), source.olderAsked)
        assertTrue(older.atStartOfAll)
        // One chat has nothing to be merged inside what is shown: no reread.
        assertFalse(older.asked)
    }

    @Test
    fun markReadReadsTheChatsThatAreUnreadOrNotKnownToBeRead() {
        val (source, inbox) = twoChats()
        val thread = ChatThread(listOf(a, b))
        val known = listOf(Chat(a, "Anna", "", 0, unread = false))
        // Chat a is known to be read; chat b is not known at all, so it is read to be safe.
        assertEquals(listOf(b), thread.unread(known))
        thread.markRead(inbox, thread.unread(known))
        assertEquals(listOf("b"), source.markedRead)
    }

    @Test
    fun markReadSkipsAChatThatGotSomethingNewSinceTheOwnerLastLooked() {
        val (source, inbox) = twoChats()
        source.addStored("a", "a1", "one", 10)
        source.addStored("b", "b1", "two", 20)
        val thread = ChatThread(listOf(a, b))
        val seen = mapOf(a to thread.newestIncoming(inbox, a), b to thread.newestIncoming(inbox, b))
        source.addStored("b", "b2", "three", 30)
        thread.markRead(inbox, listOf(a, b), ifNothingNewSince = seen)
        assertEquals(listOf("a"), source.markedRead)
    }

    @Test
    fun markReadTriesEveryChatBeforeItReportsAFailure() {
        val (source, _) = twoChats()
        val failing = object : Source by source {
            override fun markRead(chatID: String) {
                if (chatID == "a") error("down") else source.markRead(chatID)
            }
        }
        val inbox = Inbox(listOf(failing))
        val failure = runCatching { ChatThread(listOf(a, b)).markRead(inbox, listOf(a, b)) }.exceptionOrNull()
        assertEquals("down", failure?.message)
        assertEquals(listOf("b"), source.markedRead)
    }
}
