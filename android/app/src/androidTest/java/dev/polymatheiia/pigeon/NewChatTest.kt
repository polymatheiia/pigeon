package dev.polymatheiia.pigeon

import android.app.Activity
import android.app.Instrumentation
import android.os.SystemClock
import android.view.View
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.pressImeActionButton
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.CountDownLatch
import org.hamcrest.Matchers.not
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class NewChatTest {
    @get:Rule val permission = notifications()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val engine = FakeEngineApi().apply {
        people = listOf(
            Person("p1", "Ann Example"),
            Person("p2", "Ann Other"),
            Person("p3", "Bob Example"),
        )
    }

    @After
    fun cleanUp() {
        NewChat.reset()
    }

    private fun open(): ActivityScenario<NewChatActivity> {
        useFake(engine)
        return ActivityScenario.launch(NewChatActivity::class.java)
    }

    /** Nothing more is on its way: the engine queues are drained (a barrier, not a sleep). */
    private fun settles() = engineIdle()

    private fun search(text: String) {
        onView(withId(R.id.query)).perform(replaceText(text), closeSoftKeyboard())
        onView(withId(R.id.search)).perform(click())
    }

    private fun <T : Activity> ActivityScenario<T>.view(id: Int): View {
        lateinit var found: View
        onActivity { found = it.findViewById(id) }
        return found
    }

    /** The same tap twice before the screen has drawn once. */
    private fun ActivityScenario<*>.twice(id: Int) {
        val view = view(id)
        instrumentation.runOnMainSync {
            view.performClick()
            view.performClick()
        }
    }

    private fun ActivityScenario<*>.text(id: Int): String {
        var text = ""
        onActivity { text = it.findViewById<TextView>(id).run { if (visibility == View.VISIBLE) this.text.toString() else "" } }
        return text
    }

    private fun group(name: String = "Weekend", vararg picks: String) {
        onView(withId(R.id.mode_group)).perform(click())
        onView(withId(R.id.group_name)).perform(replaceText(name), closeSoftKeyboard())
        if (picks.isNotEmpty()) {
            search("Example")
            for (pick in picks) {
                shows(pick)
                onView(withText(pick)).perform(click())
            }
        }
    }

    private fun threadMonitor(): Instrumentation.ActivityMonitor =
        instrumentation.addMonitor(ThreadActivity::class.java.name, null, false)

    private fun Instrumentation.ActivityMonitor.opened(): ThreadActivity {
        val activity = waitForActivityWithTimeout(5000)
        assertNotNull("the thread did not open", activity)
        return activity as ThreadActivity
    }

    @Test
    fun typingDoesNotSearch() {
        open().use {
            onView(withId(R.id.query)).perform(replaceText("Ann"), closeSoftKeyboard())
            onView(withId(R.id.query)).perform(replaceText("Ann E"), closeSoftKeyboard())
            settles()
            assertEquals(emptyList<String>(), engine.searched)
        }
    }

    @Test
    fun submitSearchesOnce() {
        open().use { scenario ->
            onView(withId(R.id.query)).perform(replaceText("Ann"), closeSoftKeyboard())
            // A double tap in one frame.
            scenario.twice(R.id.search)
            shows("Ann Example")
            shows("Ann Other")
            settles()
            assertEquals(listOf("Ann"), engine.searched)
            assertEquals(0, engine.started.size)

            // The same search again, with its results already shown, asks for nothing.
            onView(withId(R.id.query)).perform(replaceText(" Ann "), pressImeActionButton())
            settles()
            assertEquals(listOf("Ann"), engine.searched)

            // A different one, by the keyboard's search key, is one more.
            onView(withId(R.id.query)).perform(replaceText("Bob"), pressImeActionButton())
            shows("Bob Example")
            assertEquals(listOf("Ann", "Bob"), engine.searched)
        }
    }

    @Test
    fun aSecondSubmitWaitsForTheRunningSearch() {
        val gate = CountDownLatch(1)
        engine.searchGate = gate
        open().use {
            search("Ann")
            eventually { assertEquals(listOf("Ann"), engine.searched) }
            // Another text while the first is out is not asked for.
            onView(withId(R.id.query)).perform(replaceText("Bob"), closeSoftKeyboard())
            onView(withId(R.id.search)).perform(click())
            onView(withId(R.id.query)).perform(pressImeActionButton())
            settles()
            assertEquals(listOf("Ann"), engine.searched)
            gate.countDown()
            shows("Ann Example")
            settles()
            assertEquals(listOf("Ann"), engine.searched)
        }
    }

    @Test
    fun failedSearchShowsTheErrorAndMayBeRepeated() {
        engine.searchFailure = "network down"
        open().use { scenario ->
            search("Ann")
            eventually { assertTrue(scenario.text(R.id.error).contains("network down")) }
            engine.searchFailure = null
            onView(withId(R.id.search)).perform(click())
            shows("Ann Example")
            assertEquals(listOf("Ann", "Ann"), engine.searched)
            assertEquals("", scenario.text(R.id.error))
        }
    }

    @Test
    fun onePersonOpensThread() {
        val monitor = threadMonitor()
        open().use { scenario ->
            search("Ann E")
            shows("Ann Example")
            val list = scenario.view(R.id.results) as ListView
            // A double tap in one frame.
            instrumentation.runOnMainSync {
                list.performItemClick(list.getChildAt(0), 0, list.adapter.getItemId(0))
                list.performItemClick(list.getChildAt(0), 0, list.adapter.getItemId(0))
            }
            val thread = monitor.opened()
            assertEquals(listOf("p1"), engine.started)
            assertEquals("Ann Example", thread.findViewById<TextView>(R.id.title).text.toString())
            assertEquals(emptyList<Pair<String, String>>(), engine.groups)
            eventually { assertEquals(androidx.lifecycle.Lifecycle.State.DESTROYED, scenario.state) }
            settles()
            assertEquals(listOf("p1"), engine.started)
            instrumentation.runOnMainSync { thread.finish() }
        }
    }

    @Test
    fun failedStartStaysOnScreen() {
        engine.startFailure = "network down"
        open().use { scenario ->
            search("Ann E")
            shows("Ann Example")
            onView(withText("Ann Example")).perform(click())
            eventually { assertTrue(scenario.text(R.id.error).contains("network down")) }
            shows("Ann Example")
            settles()
            assertEquals(listOf("p1"), engine.started)
            assertTrue(scenario.state != androidx.lifecycle.Lifecycle.State.DESTROYED)
        }
    }

    @Test
    fun groupNeedsNameAndTwo() {
        open().use { scenario ->
            onView(withId(R.id.mode_group)).perform(click())
            onView(withId(R.id.create_group)).check(matches(not(isEnabled())))

            onView(withId(R.id.group_name)).perform(replaceText("Weekend"), closeSoftKeyboard())
            onView(withId(R.id.create_group)).check(matches(not(isEnabled())))

            search("Example")
            shows("Ann Example")
            onView(withText("Ann Example")).perform(click())
            onView(withId(R.id.create_group)).check(matches(not(isEnabled())))
            onView(withId(R.id.create_group)).perform(click())

            onView(withText("Bob Example")).perform(click())
            eventually { onView(withId(R.id.create_group)).check(matches(isEnabled())) }

            // A name of blanks is no name.
            onView(withId(R.id.group_name)).perform(replaceText("   "), closeSoftKeyboard())
            onView(withId(R.id.create_group)).check(matches(not(isEnabled())))
            // The code refuses too, whatever the button shows.
            scenario.onActivity { it.create() }
            // So does one person fewer.
            onView(withId(R.id.group_name)).perform(replaceText("Weekend"), closeSoftKeyboard())
            onView(withText("✓ Bob Example")).perform(click())
            onView(withId(R.id.create_group)).check(matches(not(isEnabled())))
            scenario.onActivity { it.create() }
            settles()
            assertEquals(emptyList<Pair<String, String>>(), engine.groups)
        }
    }

    @Test
    fun groupNoticeShownBeforeCreate() {
        open().use { scenario ->
            onView(withId(R.id.mode_group)).perform(click())
            // The notice is there before anything is picked or typed, and stays.
            eventually {
                assertTrue(scenario.text(R.id.group_notice), scenario.text(R.id.group_notice).contains("not end-to-end encrypted"))
            }
            onView(withId(R.id.group_notice)).check(matches(isDisplayed()))
            assertEquals(emptyList<Pair<String, String>>(), engine.groups)

            group("Weekend", "Ann Example", "Bob Example")
            onView(withId(R.id.group_notice)).check(matches(isDisplayed()))
            onView(withId(R.id.create_group)).check(matches(isEnabled()))
            assertEquals(emptyList<Pair<String, String>>(), engine.groups)
            assertTrue(scenario.text(R.id.group_notice).contains("not end-to-end encrypted"))
        }
    }

    @Test
    fun groupIsCreatedWithItsNameAndPeople() {
        val monitor = threadMonitor()
        open().use { scenario ->
            group(" Weekend ", "Ann Example", "Bob Example")
            onView(withId(R.id.create_group)).perform(click())
            val thread = monitor.opened()
            assertEquals(1, engine.groups.size)
            assertEquals("Weekend", engine.groups[0].first)
            assertEquals("""["p1","p3"]""", engine.groups[0].second)
            assertEquals("Weekend", thread.findViewById<TextView>(R.id.title).text.toString())
            instrumentation.runOnMainSync { thread.finish() }
            eventually { assertEquals(androidx.lifecycle.Lifecycle.State.DESTROYED, scenario.state) }
        }
    }

    @Test
    fun doubleTapCreatesOnce() {
        val monitor = threadMonitor()
        open().use { scenario ->
            group("Weekend", "Ann Example", "Bob Example")
            scenario.twice(R.id.create_group)
            monitor.opened()
            settles()
            assertEquals(1, engine.groups.size)
        }
    }

    @Test
    fun failedCreateStaysOnScreen() {
        engine.groupFailure = "network down"
        open().use { scenario ->
            group("Weekend", "Ann Example", "Bob Example")
            onView(withId(R.id.create_group)).perform(click())
            eventually { assertTrue(scenario.text(R.id.error), scenario.text(R.id.error).contains("network down")) }
            settles()
            // Nothing is tried again by itself.
            assertEquals(1, engine.groups.size)
            // The name and the people are still there.
            assertEquals("Weekend", scenario.text(R.id.group_name))
            shows("✓ Ann Example")
            shows("✓ Bob Example")
            assertTrue(scenario.state != androidx.lifecycle.Lifecycle.State.DESTROYED)
            // The owner may try again, and that is one more request.
            onView(withId(R.id.create_group)).check(matches(isEnabled()))
            engine.groupFailure = null
            onView(withId(R.id.create_group)).perform(click())
            eventually { assertEquals(2, engine.groups.size) }
        }
    }

    @Test
    fun groupMaybeCreatedIsNotOfferedAgain() {
        engine.groupFailure = GROUP_MAYBE_CREATED + " no answer"
        open().use { scenario ->
            group("Weekend", "Ann Example", "Bob Example")
            onView(withId(R.id.create_group)).perform(click())
            eventually { assertTrue(scenario.text(R.id.error), scenario.text(R.id.error).contains("may already have created")) }
            // Not the engine's text, and no plain second try.
            assertFalse(scenario.text(R.id.error).contains(GROUP_MAYBE_CREATED))
            onView(withId(R.id.create_group)).check(matches(not(isEnabled())))
            scenario.onActivity { it.create() }
            scenario.twice(R.id.create_group)
            settles()
            assertEquals(1, engine.groups.size)
            assertEquals("Weekend", scenario.text(R.id.group_name))

            // A turn of the screen does not unlock it.
            scenario.recreate()
            eventually { assertTrue(scenario.text(R.id.error).contains("may already have created")) }
            onView(withId(R.id.create_group)).check(matches(not(isEnabled())))
            scenario.onActivity { it.create() }
            settles()
            assertEquals(1, engine.groups.size)
        }
        // Leaving and coming back does not lift it: only the labelled action does.
        engine.groupFailure = null
        open().use { scenario ->
            eventually { assertTrue(scenario.text(R.id.error).contains("may already have created")) }
            onView(withId(R.id.make_again)).check(matches(isDisplayed())).perform(click())
            eventually { assertEquals("", scenario.text(R.id.error)) }
            group("Weekend", "Ann Example", "Bob Example")
            onView(withId(R.id.create_group)).perform(click())
            eventually { assertEquals(2, engine.groups.size) }
        }
    }

    /** The answer can come after the owner has gone: it still counts. */
    @Test
    fun aGroupThatMayExistIsRememberedWhenTheScreenWasLeft() {
        val gate = CountDownLatch(1)
        engine.groupGate = gate
        engine.groupFailure = GROUP_MAYBE_CREATED + " no answer"
        open().use { scenario ->
            group("Weekend", "Ann Example", "Bob Example")
            onView(withId(R.id.create_group)).perform(click())
            eventually { assertEquals(1, engine.groups.size) }
            scenario.onActivity { it.finish() }
            eventually { assertEquals(androidx.lifecycle.Lifecycle.State.DESTROYED, scenario.state) }
        }
        gate.countDown()
        eventually { assertTrue(NewChat.groupMaybeCreated != 0L) }

        // A new screen starts locked, and says why.
        ActivityScenario.launch(NewChatActivity::class.java).use { scenario ->
            eventually { assertTrue(scenario.text(R.id.error).contains("may already have created")) }
            onView(withId(R.id.create_group)).check(matches(not(isEnabled())))
            onView(withId(R.id.make_again)).check(matches(isDisplayed()))
            scenario.onActivity { it.create() }
            settles()
            assertEquals(1, engine.groups.size)

            // Only the labelled action lifts it.
            engine.groupFailure = null
            onView(withText("Make it again")).perform(click())
            eventually { assertEquals(0L, NewChat.groupMaybeCreated) }
            onView(withId(R.id.make_again)).check(matches(not(isDisplayed())))
            group("Weekend", "Ann Example", "Bob Example")
            onView(withId(R.id.create_group)).check(matches(isEnabled())).perform(click())
            eventually { assertEquals(2, engine.groups.size) }
        }
    }

    @Test
    fun recreateMidCreateDoesNotAskAgain() {
        val gate = CountDownLatch(1)
        engine.groupGate = gate
        val monitor = threadMonitor()
        open().use { scenario ->
            group("Weekend", "Ann Example", "Bob Example")
            onView(withId(R.id.create_group)).perform(click())
            eventually { assertEquals(1, engine.groups.size) }

            scenario.recreate()
            settles()
            // The new screen knows one is under way and does not offer another.
            onView(withId(R.id.create_group)).check(matches(not(isEnabled())))
            scenario.onActivity { it.create() }
            assertEquals(1, engine.groups.size)

            gate.countDown()
            monitor.opened()
            settles()
            assertEquals(1, engine.groups.size)
        }
    }

    @Test
    fun recreateKeepsTheResultsAndThePicks() {
        open().use { scenario ->
            group("Weekend", "Ann Example")
            scenario.recreate()
            shows("✓ Ann Example")
            shows("Bob Example")
            assertEquals("Weekend", scenario.text(R.id.group_name))
            assertEquals(listOf("Example"), engine.searched)
        }
    }

    @Test
    fun aNameLessPersonGetsAFallbackTitle() {
        engine.found = listOf(Person("p9", ""))
        val monitor = threadMonitor()
        open().use {
            search("anything")
            shows("(no name)")
            onView(withText("(no name)")).perform(click())
            val thread = monitor.opened()
            assertEquals("(no name)", thread.findViewById<TextView>(R.id.title).text.toString())
            assertEquals(listOf("p9"), engine.started)
            instrumentation.runOnMainSync { thread.finish() }
        }
    }

    @Test
    fun anUnnamedChatHasAFallbackInTheList() {
        engine.addChat("c9", "")
        useFake(engine)
        ActivityScenario.launch(ChatListActivity::class.java).use { shows("(no name)") }
    }

    @Test
    fun stoppedEngineRefusesEverything() {
        open().use { scenario ->
            onView(withId(R.id.mode_group)).perform(click())
            onView(withId(R.id.group_name)).perform(replaceText("Weekend"), closeSoftKeyboard())
            search("Example")
            shows("Ann Example")
            onView(withText("Ann Example")).perform(click())
            onView(withText("Bob Example")).perform(click())
            onView(withId(R.id.create_group)).check(matches(isEnabled()))
            val searched = engine.searched.size

            engine.halt("checkpoint")
            eventually { assertEquals(Halts.headline("checkpoint", "Messenger"), scenario.text(R.id.halt)) }
            eventually { onView(withId(R.id.create_group)).check(matches(not(isEnabled()))) }
            scenario.onActivity { it.create() }
            eventually { assertTrue(scenario.text(R.id.error).contains("confirm it is you")) }
            search("Bob")
            settles()
            assertEquals(searched, engine.searched.size)
            assertEquals(emptyList<Pair<String, String>>(), engine.groups)
            assertEquals(emptyList<String>(), engine.started)
        }
    }

    @Test
    fun chatListOpensTheScreen() {
        useFake(engine)
        val monitor = instrumentation.addMonitor(NewChatActivity::class.java.name, null, false)
        ActivityScenario.launch(ChatListActivity::class.java).use {
            onView(withId(R.id.new_chat)).perform(click())
            val screen = monitor.waitForActivityWithTimeout(5000)
            assertNotNull(screen)
            instrumentation.runOnMainSync { screen.finish() }
        }
    }
}
