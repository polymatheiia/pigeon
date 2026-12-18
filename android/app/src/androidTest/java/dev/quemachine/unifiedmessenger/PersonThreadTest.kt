package dev.quemachine.unifiedmessenger

import org.junit.Assert.assertEquals
import org.junit.Test

/** A person's thread over several chats of one network, each with its own message numbers. */
class PersonThreadTest {
    @Test
    fun eachChatPagesFromItsOwnMessageNotAnotherChats() {
        val source = FakeSource()
        source.addChat("a", "Anna")
        source.addChat("b", "Anna")
        source.addStored("a", "a1", "one", 10)
        source.addStored("b", "b2", "two", 20)
        source.addStored("a", "a3", "three", 30)
        source.addStored("b", "b4", "four", 40)
        val chats = listOf(ChatKey("fake", "a"), ChatKey("fake", "b"))
        val inbox = Inbox(listOf(source))

        // The oldest shown message is b4: chat a has no message of that number.
        val shown = listOf(Message("b4", "Carol", "four", "", 40, false, chat = chats[1]))
        val older = PersonThread.page(inbox, chats, shown, emptySet())
        assertEquals(listOf("a1", "b2", "a3"), older.messages.map { it.id })
    }
}
