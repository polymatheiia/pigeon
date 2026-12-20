package dev.quemachine.unifiedmessenger

import android.view.View
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withId
import org.hamcrest.CoreMatchers.allOf
import org.hamcrest.CoreMatchers.instanceOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** A WhatsApp call that rings has one action on its line in the thread, Decline; no network does more. */
class CallDeclineTest {
    @get:Rule val permission = notifications()

    private val now = System.currentTimeMillis()
    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "hello", now - 600_000)
        add("c1", "m2", "Missed voice call", now - 500_000, call = CallEntry(false, CallState.MISSED))
        add("c1", "m3", "Incoming call. Use the WhatsApp app to answer.", now - 1000, call = CallEntry(false, CallState.ONGOING))
    }

    @Before fun start() {
        AppSettings(context).clear()
        useFake(fake)
    }

    @After fun stop() {
        AppSettings(context).clear()
        Engine.reset()
    }

    private fun open() = ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example"))

    private fun ActivityScenario<ThreadActivity>.declineButtons(): List<Pair<String, Int>> {
        var found = emptyList<Pair<String, Int>>()
        onActivity { activity ->
            val list = activity.findViewById<ListView>(R.id.messages)
            found = (0 until list.childCount).map { list.getChildAt(it) }.map {
                it.findViewById<TextView>(R.id.body).text.toString() to it.findViewById<Button>(R.id.call_decline).visibility
            }
        }
        return found
    }

    @Test
    fun onlyTheRingingCallHasADeclineButton() {
        open().use { screen ->
            eventually {
                val rows = screen.declineButtons()
                assertTrue(rows.size >= 2)
                assertEquals("Incoming voice call", rows.last().first)
                assertEquals(View.VISIBLE, rows.last().second)
                assertTrue("only the ringing call has the button", rows.dropLast(1).all { it.second == View.GONE })
                assertTrue(rows.any { it.first == "Missed voice call" })
            }
        }
    }

    @Test
    fun decliningAsksTheEngineOnceAndTheLineSaysDeclined() {
        open().use { screen ->
            eventually { assertEquals(View.VISIBLE, screen.declineButtons().last().second) }
            onView(allOf(withId(R.id.call_decline), androidx.test.espresso.matcher.ViewMatchers.isDisplayed())).perform(click())
            eventually { assertEquals(listOf("m3"), fake.declined) }
            eventually {
                val rows = screen.declineButtons()
                assertEquals("Declined voice call", rows.last().first)
                assertEquals(View.GONE, rows.last().second)
            }
        }
    }

    @Test
    fun aRefusedDeclineIsSaidAndTheCallKeepsItsButton() {
        fake.declineFailure = "that call is over"
        open().use { screen ->
            eventually { assertEquals(View.VISIBLE, screen.declineButtons().last().second) }
            onView(allOf(withId(R.id.call_decline), androidx.test.espresso.matcher.ViewMatchers.isDisplayed())).perform(click())
            eventually {
                var text = ""
                screen.onActivity { text = it.findViewById<TextView>(R.id.error).text.toString() }
                assertTrue(text, text.contains("that call is over"))
            }
            assertEquals(View.VISIBLE, screen.declineButtons().last().second)
            assertTrue(fake.declined.isEmpty())
        }
    }

    @Test
    fun theWhatsAppSourceDeclinesThroughItsEngine() {
        val source = whatsAppSource("whatsapp1", fake)
        source.calls!!.decline("m3", false)
        assertEquals(listOf("m3"), fake.declined)
    }
}
