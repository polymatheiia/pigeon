package dev.quemachine.unifiedmessenger

import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.swipeDown
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ThreadTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "hello there", 1000)
    }

    private fun openThread(): ActivityScenario<ThreadActivity> {
        useFake(fake)
        return ActivityScenario.launch(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example"))
    }

    @Test
    fun openingShowsTheMessageAndMarksItRead() {
        openThread().use {
            shows("hello there")
            eventually { assertEquals(listOf("c1"), fake.markedRead) }

            fake.deliver("c1", "m2", "still there?", 2000)
            shows("still there?")
            eventually { assertEquals(listOf("c1", "c1"), fake.markedRead) }
        }
    }

    @Test
    fun sendsOnceAndShowsHowItWent() {
        openThread().use {
            shows("hello there")
            onView(withId(R.id.text)).perform(replaceText("yo"))
            onView(withId(R.id.send)).perform(click())
            shows("yo")
            shows("sent")
            assertEquals(listOf("yo"), fake.sent)
            onView(withId(R.id.text)).check(matches(withText("")))
            // A message of one's own does not call for another receipt.
            assertEquals(listOf("c1"), fake.markedRead)
        }
    }

    @Test
    fun showsFailedAndUnknownSends() {
        fake.add("c1", "m2", "lost", 2000, fromMe = true, status = "failed")
        fake.add("c1", "m3", "who knows", 3000, fromMe = true, status = "unknown")
        openThread().use {
            shows("failed")
            shows("unknown")
        }
    }

    @Test
    fun aRefusedSendKeepsTheText() {
        fake.sendFailure = "no connection"
        openThread().use {
            shows("hello there")
            onView(withId(R.id.text)).perform(replaceText("yo"))
            onView(withId(R.id.send)).perform(click())
            shows("no connection")
            onView(withId(R.id.text)).check(matches(withText("yo")))
        }
    }

    /** Stored pages come first; only then is the network asked. */
    @Test
    fun scrollingUpLoadsStoredThenOlder() {
        fake.add("c1", "m2", "two", 2000)
        fake.add("c1", "m3", "three", 3000)
        openThread().use {
            shows("three")
            onView(withText("hello there")).check(doesNotExist())
            assertEquals(0, fake.olderRequests)

            onView(withId(R.id.messages)).perform(swipeDown())
            shows("hello there")
            assertEquals(0, fake.olderRequests)

            onView(withId(R.id.messages)).perform(swipeDown())
            shows("Beginning of history")
            eventually { assertEquals(1, fake.olderRequests) }
            onView(withId(R.id.messages)).perform(swipeDown())
            assertEquals(1, fake.olderRequests)
        }
    }

    @Test
    fun aHaltedSessionShowsTheReasonAndNoSendBox() {
        fake.haltedCode = "checkpoint"
        openThread().use {
            shows("hello there")
            shows("Stopped: checkpoint. Nothing more is sent to Messenger.")
            onView(withId(R.id.send_box)).check(matches(withEffectiveVisibility(Visibility.GONE)))
            onView(withId(R.id.messages)).perform(swipeDown())
            assertEquals(0, fake.olderRequests)
            assertEquals(emptyList<String>(), fake.markedRead)
        }
    }
}
