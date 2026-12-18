package dev.quemachine.unifiedmessenger

import org.junit.Assert.assertEquals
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
        val older = PersonThread.page(inbox, listOf(a, b), shown, emptySet())
        assertEquals(listOf("a1", "b2", "a3"), older.messages.map { it.id })
    }

    @Test
    fun aPageIsNeverCutInsideAChatThatHasMoreStored() {
        val (source, inbox) = twoChats(pageLimit = 2)
        for ((id, ms) in listOf("a1" to 10L, "a3" to 30L, "a5" to 50L)) source.addStored("a", id, id, ms)
        for ((id, ms) in listOf("b2" to 20L, "b4" to 40L, "b6" to 60L)) source.addStored("b", id, id, ms)

        // Each chat gives its newest two; b4 is the oldest that has more behind it and the newest of those, so
        // nothing older than it is let through: a1 and b2 belong to the next page.
        val first = PersonThread.page(inbox, listOf(a, b), emptyList(), emptySet())
        assertEquals(listOf("b4", "a5", "b6"), first.messages.map { it.id })
        assertTrue(first.behind.isEmpty())

        val second = PersonThread.page(inbox, listOf(a, b), first.messages, emptySet())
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
        val older = PersonThread.page(inbox, listOf(a, b), shown, setOf(a, b))
        assertEquals(listOf("b0", "b1"), older.messages.map { it.id })
    }

    @Test
    fun aMessageOfTheSameMillisecondAsTheOldestShownIsStillReached() {
        val (source, inbox) = twoChats()
        source.addStored("a", "a3", "three", 20)
        source.addStored("a", "a7", "seven", 20)
        val shown = listOf(Message("a7", "Carol", "seven", "", 20, false, chat = a))
        assertEquals(listOf("a3"), PersonThread.page(inbox, listOf(a), shown, emptySet()).messages.map { it.id })
    }

    @Test
    fun aChatWithNothingOlderThatMayStillLoadHoldsTheThreadUntilAsked() {
        val (source, inbox) = twoChats()
        source.addStored("a", "a1", "one", 10)
        source.addStored("a", "a3", "three", 30)
        source.addStored("b", "b4", "four", 40)
        val shown = listOf(Message("b4", "Carol", "four", "", 40, false, chat = b))

        // Chat b has nothing before b4 stored, and its network may have more: nothing passes it.
        val held = PersonThread.page(inbox, listOf(a, b), shown, emptySet())
        assertTrue(held.messages.isEmpty())
        assertEquals(listOf(b), held.behind)

        // Once the network says it has no more, the thread goes on.
        val free = PersonThread.page(inbox, listOf(a, b), shown, setOf(b))
        assertEquals(listOf("a1", "a3"), free.messages.map { it.id })
        assertTrue(free.behind.isEmpty())
    }

    @Test
    fun backPagesUntilTheThreadReachesTheTimeAsked() {
        val (source, inbox) = twoChats(pageLimit = 2)
        for ((id, ms) in listOf("a1" to 10L, "a3" to 30L, "a5" to 50L)) source.addStored("a", id, id, ms)
        for ((id, ms) in listOf("b2" to 20L, "b4" to 40L, "b6" to 60L)) source.addStored("b", id, id, ms)

        val newest = PersonThread.page(inbox, listOf(a, b), emptyList(), emptySet()).messages
        val all = PersonThread.back(inbox, listOf(a, b), newest, 10, emptySet())
        assertEquals(listOf("a1", "b2", "a3", "b4", "a5", "b6"), all.map { it.id })
    }
}
