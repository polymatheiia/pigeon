package dev.polymatheiia.pigeon

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.Spinner
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Which network the one New chat screen is for: what it offers, and where it starts. */
class NewChatNetworkTest {
    @get:Rule val permission = notifications()

    private val messenger = FakeEngineApi().apply { people = listOf(Person("m1", "Ann Messenger")) }
    private val one = FakeSource("one", "Network One").apply { people = listOf(Person("o1", "Ann One")) }
    private val two = FakeSource("two", "Network Two").apply { people = listOf(Person("t1", "Ann Two")) }

    @Before
    fun fresh() {
        NewChat.reset()
        context.getSharedPreferences("new-chat", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun cleanUp() {
        fresh()
        Engine.reset()
    }

    private fun ActivityScenario<NewChatActivity>.offered(): List<String> {
        var names = emptyList<String>()
        onActivity { activity ->
            val spinner = activity.findViewById<Spinner>(R.id.account)
            if (spinner.isShown) names = (0 until spinner.count).map { spinner.getItemAtPosition(it).toString() }
        }
        return names
    }

    private fun ActivityScenario<NewChatActivity>.chosen(): String? {
        var name: String? = null
        onActivity { name = it.findViewById<Spinner>(R.id.account).selectedItem?.toString() }
        return name
    }

    private fun ActivityScenario<NewChatActivity>.haltShown(): Boolean {
        var shown = false
        onActivity { shown = it.findViewById<View>(R.id.halt).isShown }
        return shown
    }

    private fun search(text: String) {
        onView(withId(R.id.query)).perform(replaceText(text), closeSoftKeyboard())
        onView(withId(R.id.search)).perform(click())
    }

    private fun choose(name: String) {
        onView(withId(R.id.account)).perform(click())
        eventually { onView(withText(name)).perform(click()) }
    }

    @Test
    fun aStoppedMessengerIsNotOfferedAndTheScreenStartsOnOneThatWorks() {
        messenger.halt("logged-out")
        useFake(messenger, one, two)
        ActivityScenario.launch(NewChatActivity::class.java).use { screen ->
            eventually { assertEquals(listOf("Network One", "Network Two"), screen.offered()) }
            assertEquals("Network One", screen.chosen())
            assertTrue("another network's stop is shown", !screen.haltShown())
            search("Ann")
            shows("Ann One")
            assertEquals(emptyList<String>(), messenger.searched)
        }
    }

    @Test
    fun aNetworkWithoutALoginIsNotOffered() {
        messenger.isLoggedIn = false
        useFake(messenger, one, two)
        ActivityScenario.launch(NewChatActivity::class.java).use { screen ->
            eventually { assertEquals(listOf("Network One", "Network Two"), screen.offered()) }
            assertEquals("Network One", screen.chosen())
        }
    }

    /** With one network left the screen still says which one it is. */
    @Test
    fun theOnlyNetworkThatWorksIsNamed() {
        messenger.halt("logged-out")
        two.currentState = SourceState(stopped = "ended")
        useFake(messenger, one, two)
        ActivityScenario.launch(NewChatActivity::class.java).use { screen ->
            eventually { assertEquals(listOf("Network One"), screen.offered()) }
        }
    }

    @Test
    fun theChoiceHasALabelThatShowsWithIt() {
        fun ActivityScenario<NewChatActivity>.label(): TextView? {
            var found: TextView? = null
            fun all(view: View): List<View> = listOf(view) + ((view as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { all(g.getChildAt(it)) } } ?: emptyList())
            onActivity { a -> found = all(a.window.decorView).filterIsInstance<TextView>().firstOrNull { it.labelFor == R.id.account } }
            return found
        }
        useFake(messenger, one)
        ActivityScenario.launch(NewChatActivity::class.java).use { screen ->
            eventually { assertEquals(listOf("Messenger", "Network One"), screen.offered()) }
            assertEquals("Network", screen.label()?.text?.toString())
            assertEquals(true, screen.label()?.isShown)
        }
        useFake(messenger)
        ActivityScenario.launch(NewChatActivity::class.java).use { screen ->
            engineIdle()
            assertEquals(false, screen.label()?.isShown)
        }
    }

    @Test
    fun theScreenStartsOnTheNetworkUsedLast() {
        useFake(messenger, one, two)
        ActivityScenario.launch(NewChatActivity::class.java).use { screen ->
            eventually { assertEquals(3, screen.offered().size) }
            assertEquals("Messenger", screen.chosen())
            choose("Network Two")
            search("Ann")
            shows("Ann Two")
        }
        ActivityScenario.launch(NewChatActivity::class.java).use { screen ->
            eventually { assertEquals("Network Two", screen.chosen()) }
        }
        // The one used last has stopped since: the first that works.
        two.currentState = SourceState(stopped = "ended")
        ActivityScenario.launch(NewChatActivity::class.java).use { screen ->
            eventually { assertEquals(listOf("Messenger", "Network One"), screen.offered()) }
            assertEquals("Messenger", screen.chosen())
        }
        // Or it is gone altogether.
        useFake(messenger, one)
        ActivityScenario.launch(NewChatActivity::class.java).use { screen ->
            eventually { assertEquals(listOf("Messenger", "Network One"), screen.offered()) }
            assertEquals("Messenger", screen.chosen())
        }
    }

    /** What the owner found is on that network: a stop is told, and nothing moves to another account by itself. */
    @Test
    fun aNetworkThatStopsMeanwhileStaysChosen() {
        useFake(messenger, one)
        ActivityScenario.launch(NewChatActivity::class.java).use { screen ->
            eventually { assertEquals(2, screen.offered().size) }
            search("Ann")
            shows("Ann Messenger")
            messenger.halt("checkpoint")
            eventually { assertTrue(screen.haltShown()) }
            engineIdle()
            assertEquals("Messenger", screen.chosen())
            shows("Ann Messenger")
            assertEquals(listOf("Messenger", "Network One"), screen.offered())
        }
    }
}
