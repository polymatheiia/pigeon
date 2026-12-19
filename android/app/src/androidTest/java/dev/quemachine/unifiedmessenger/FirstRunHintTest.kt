package dev.quemachine.unifiedmessenger

import android.view.View
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.longClick
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

private fun shown(visibility: Visibility) = matches(withEffectiveVisibility(visibility))

/** A line that says a press and hold opens a chat's actions: once, on the first run. */
class FirstRunHintTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply { addChat("c1", "Bob Example"); add("c1", "m1", "hi", 1000) }

    @Before fun start() {
        useFake(fake)
        Hints(context).clear()
    }

    @After fun stop() {
        Hints(context).markSeen(Hints.LONG_PRESS)
        Engine.reset()
    }

    @Test
    fun theFirstRunSaysHowToOpenAChatsActionsAndAPressAndHoldTakesTheLineAway() {
        launch<ChatListActivity>().use {
            shows("Bob Example")
            eventually { onView(withId(R.id.row_hint)).check(shown(Visibility.VISIBLE)) }
            onView(withText("Bob Example")).perform(longClick())
            // Its actions open in a dialog.
            eventually { onView(withText("Pin")).check(matches(androidx.test.espresso.matcher.ViewMatchers.isDisplayed())) }
            androidx.test.espresso.Espresso.pressBack()
            eventually { onView(withId(R.id.row_hint)).check(shown(Visibility.GONE)) }
            assertTrue(Hints(context).seen(Hints.LONG_PRESS))
        }
        launch<ChatListActivity>().use {
            shows("Bob Example")
            onView(withId(R.id.row_hint)).check(shown(Visibility.GONE))
        }
    }

    @Test
    fun tappingTheLineTakesItAwayForGoodToo() {
        launch<ChatListActivity>().use {
            eventually { onView(withId(R.id.row_hint)).check(shown(Visibility.VISIBLE)) }
            onView(withId(R.id.row_hint)).perform(click())
            eventually { onView(withId(R.id.row_hint)).check(shown(Visibility.GONE)) }
            assertTrue(Hints(context).seen(Hints.LONG_PRESS))
        }
    }

    @Test
    fun noLineWithNoChatsToPressOn() {
        useFake(FakeEngineApi())
        launch<ChatListActivity>().use {
            onView(withId(R.id.row_hint)).check(shown(Visibility.GONE))
        }
    }
}
