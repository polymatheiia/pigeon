package dev.polymatheiia.pigeon

import android.app.NotificationManager
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.longClick
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.core.app.ActivityScenario
import org.hamcrest.Matchers.containsString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private fun absent(text: String) = eventually { onView(withText(text)).check(doesNotExist()) }

class SearchOrganiseScreenTest {
    @get:Rule val permission = notifications()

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

    private val realPicker = TimePick.picker

    @Before fun start() {
        TimePick.picker = { _, _, done -> done(chosenTime) }
    }

    @After fun end() {
        TimePick.picker = realPicker
        Engine.reset()
    }

    private var chosenTime = System.currentTimeMillis() + 3_600_000

    private fun type(query: String) = onView(withId(R.id.search)).perform(replaceText(query))

    @Test
    fun searchShowsResultsFromEveryNetworkWithItsName() {
        fake.searchHits = listOf(SearchHit(ChatKey("messenger", "c1"), "Bob Example", false, "m1", "the lake house", 1000, false))
        other.hits = listOf(SearchHit(ChatKey("fake", "c1"), "Carol Example", false, "o1", "lake day", 5000, false))
        useFake(fake, other)
        launch<ChatListActivity>().use {
            shows("Bob Example")
            type("lake")
            shows("lake day")
            shows("the lake house")
        }
    }

    @Test
    fun searchDoesNotWaitBehindAReadThatIsStuckOnTheNetwork() {
        fake.searchHits = listOf(SearchHit(ChatKey("messenger", "c1"), "Bob Example", false, "m1", "the lake house", 1000, false))
        useFake(fake)
        launch<ChatListActivity>().use {
            shows("Bob Example")
            val stuck = java.util.concurrent.CountDownLatch(1)
            val started = java.util.concurrent.CountDownLatch(1)
            // What a Telegram sender name or a slow banner check does to the one reading thread.
            Engine.read(context, { started.countDown(); stuck.await(30, java.util.concurrent.TimeUnit.SECONDS) }) {}
            try {
                assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
                type("lake")
                shows("the lake house")
            } finally {
                stuck.countDown()
            }
        }
    }

    @Test
    fun nothingFoundSaysSo() {
        useFake(fake, other)
        launch<ChatListActivity>().use {
            shows("Bob Example")
            type("zzz")
            shows("Nothing found")
        }
    }

    @Test
    fun aNetworkThatCouldNotBeSearchedIsNamed() {
        other.messageSearchError = "the other network is down"
        useFake(fake, other)
        launch<ChatListActivity>().use {
            shows("Bob Example")
            type("anything")
            shows("Not searched: the other network is down")
        }
    }

    @Test
    fun clearingTheBoxBringsTheChatsBack() {
        useFake(fake, other)
        launch<ChatListActivity>().use {
            shows("Bob Example")
            type("zzz")
            shows("Nothing found")
            type("")
            shows("Bob Example")
            absent("Nothing found")
        }
    }

    @Test
    fun aMessageResultOpensTheThreadAtThatMessage() {
        for (i in 1..120) fake.add("c1", "old$i", if (i == 3) "old message 3" else "filler $i", 10_000L + i)
        fake.searchHits = listOf(SearchHit(ChatKey("messenger", "c1"), "Bob Example", false, "old3", "old message 3", 10_003, false))
        useFake(fake)
        launch<ChatListActivity>().use {
            shows("Bob Example")
            type("old mess")
            shows("old message 3")
            onView(withText("old message 3")).perform(click())
            eventually { onView(withId(R.id.send)).check(matches(isDisplayed())) }
            shows("old message 3")
        }
    }

    @Test
    fun pinningMovesARowToTheTop() {
        useFake(fake, other)
        launch<ChatListActivity>().use {
            shows("Dan Example")
            onView(withText("Bob Example")).perform(longClick())
            onView(withText("Pin")).perform(click())
            eventually { assertEquals(setOf("messenger" to "c1"), fake.pinned) }
            described("Messenger, pinned")
            onView(withText("Bob Example")).perform(longClick())
            shows("Unpin")
            onView(withText("Unpin")).perform(click())
            eventually { assertTrue(fake.pinned.isEmpty()) }
        }
    }

    @Test
    fun snoozedRowLeavesAllAndUnreadAndShowsUnderSnoozed() {
        fake.deliver("c1", "m3", "unread one", 4000)
        useFake(fake, other)
        launch<ChatListActivity>().use {
            shows("Bob Example")
            onView(withText("Bob Example")).perform(longClick())
            onView(withText("Snooze")).perform(click())
            eventually { assertEquals(chosenTime, fake.snoozes[("messenger" to "c1")]?.untilMS) }
            absent("Bob Example")
            onView(withId(R.id.filter_unread)).perform(click())
            absent("Bob Example")
            onView(withId(R.id.filter_snoozed)).perform(click())
            shows("Bob Example")
            absent("Dan Example")
            onView(withText("Bob Example")).perform(longClick())
            onView(withText("End snooze")).perform(click())
            eventually { assertTrue(fake.snoozes.isEmpty()) }
            absent("Bob Example")
        }
    }

    @Test
    fun aMessageToASnoozedChatMakesNoNotification() {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.cancelAll()
        useFake(fake)
        openEngine()
        fake.snooze("messenger", "c1", System.currentTimeMillis() + 3_600_000)
        fake.deliver("c1", "m3", "psst", 4000)
        fake.deliver("c2", "m4", "hello from Dan", 5000)
        eventually { assertEquals(1, manager.activeNotifications.count { it.id == Notifier.CHAT_NOTIFICATION }) }
        assertEquals("um://chat/messenger/c2", addressOfTag(manager.activeNotifications.first { it.id == Notifier.CHAT_NOTIFICATION }.tag))
    }

    @Test
    fun theScheduledFilterOpensTheScheduledScreen() {
        fake.schedule("c1", "later text", System.currentTimeMillis() + 3_600_000)
        useFake(fake)
        launch<ChatListActivity>().use {
            shows("Bob Example")
            onView(withId(R.id.filter_scheduled)).perform(androidx.test.espresso.action.ViewActions.scrollTo(), click())
            shows("Scheduled messages")
            eventually { onView(withText(containsString("later text"))).check(matches(isDisplayed())) }
        }
    }
}
