package dev.quemachine.unifiedmessenger

import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class InboxTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "hello there", 1000)
    }
    private val other = FakeSource().apply {
        addChat("c1", "Carol Example")
        deliver("c1", "o1", "from elsewhere", 2000)
    }

    @Test
    fun mergesBothNetworksNewestFirst() {
        fake.addChat("c2", "Dan Example")
        fake.add("c2", "m2", "newest", 3000)
        useFake(fake, other)
        openEngine()

        val (chats, failures) = Engine.inbox(fake).chats()

        assertEquals(listOf("Dan Example", "Carol Example", "Bob Example"), chats.map { it.name })
        assertEquals(
            listOf(ChatKey("messenger", "c2"), ChatKey("fake", "c1"), ChatKey("messenger", "c1")),
            chats.map { it.key },
        )
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun aFailingSourceLeavesTheOthers() {
        other.chatsError = "the other network is down"
        useFake(fake, other)
        launch<ChatListActivity>().use {
            shows("Bob Example")
            shows("the other network is down")
        }
    }

    /** Both networks have a chat c1: each row has to reach its own. */
    @Test
    fun aRowSendsToItsOwnNetwork() {
        useFake(fake, other)
        launch<ChatListActivity>().use {
            shows("Carol Example")
            onView(withText("Carol Example")).perform(click())
            shows("from elsewhere")
            onView(withId(R.id.text)).perform(replaceText("yo"))
            onView(withId(R.id.send)).perform(click())
            shows("yo")
            assertEquals(listOf("c1" to "yo"), other.sent)
            assertEquals(emptyList<String>(), fake.sent)
        }
    }

    @Test
    fun aStoppedMessengerDoesNotStopTheOtherNetwork() {
        fake.haltedCode = "checkpoint"
        useFake(fake, other)
        launch<ChatListActivity>().use {
            shows("Carol Example")
            onView(withText("Carol Example")).perform(click())
            shows("from elsewhere")
            eventually { assertEquals(listOf("c1"), other.markedRead) }
            onView(withId(R.id.text)).perform(replaceText("yo"))
            onView(withId(R.id.send)).perform(click())
            shows("yo")
        }
    }

    @Test
    fun anEventWithoutANetworkIsMessengers() {
        val plain = parseEvent("""{"type":"message","chatID":"c1","messageID":"m1","status":"","notify":true}""")
        assertEquals(SourceEvent("message", ChatKey("messenger", "c1"), "m1", true, ""), plain)
        val named = parseEvent("""{"type":"chat","chatID":"c1","network":"fake"}""")
        assertEquals(SourceEvent("chat", ChatKey("fake", "c1"), "", false, ""), named)
    }
}
