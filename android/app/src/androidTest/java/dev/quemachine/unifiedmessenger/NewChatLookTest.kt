package dev.quemachine.unifiedmessenger

import android.content.res.Configuration
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.ListView
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.matcher.ViewMatchers.withId
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The new-chat screen on the tokens: dp and sp, the owner's accent, and a mode that is not told by colour alone. */
class NewChatLookTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply { people = listOf(Person("p1", "Ann Example"), Person("p2", "Bob Example")) }

    @Before fun start() {
        AppSettings(context).clear()
        AppSettings(context).accent = 0xFF0F766E.toInt()
        useFake(fake)
    }

    @After fun stop() {
        AppSettings(context).clear()
        NewChat.reset()
        Engine.reset()
    }

    private val night get() = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private fun palette() = LookChoices.resolved(AppSettings(context), night)

    @Test
    fun theScreenMeetsTheFloorsAndEveryButtonIsOnTheAccent() {
        launch<NewChatActivity>().use { screen ->
            shows("One person")
            onView(withId(R.id.query)).perform(replaceText("Example"), closeSoftKeyboard())
            onView(withId(R.id.search)).perform(click())
            shows("Ann Example")
            screen.onActivity { activity ->
                ScreenRules.check(activity.window.decorView)
                assertEquals(palette().accent, ScreenRules.fillOf(activity.findViewById<Button>(R.id.search)))
            }
        }
    }

    @Test
    fun theChosenModeIsToldByFillBoldAndStateNotByFadingAlone() {
        launch<NewChatActivity>().use { screen ->
            shows("One person")
            screen.onActivity { activity ->
                val person = activity.findViewById<Button>(R.id.mode_person)
                val group = activity.findViewById<Button>(R.id.mode_group)
                assertEquals(palette().accent, ScreenRules.fillOf(person))
                assertNotEquals(palette().accent, ScreenRules.fillOf(group))
                assertEquals(1f, person.alpha, 0f)
                assertEquals("the unchosen one is not faded", 1f, group.alpha, 0f)
                assertTrue(person.typeface.isBold)
                assertTrue(!group.typeface.isBold)
                fun state(b: Button) = AccessibilityNodeInfo().also { b.onInitializeAccessibilityNodeInfo(it) }.stateDescription?.toString()
                assertEquals("Selected", state(person))
                assertEquals("Not selected", state(group))
                // the unchosen one is outlined, so it still reads as a button
                assertTrue(PaletteGenerator.contrast(group.textColors.defaultColor, palette().surface) >= PaletteGenerator.TEXT)
            }
            onView(withId(R.id.mode_group)).perform(click())
            screen.onActivity { activity ->
                assertEquals(palette().accent, ScreenRules.fillOf(activity.findViewById(R.id.mode_group)))
                assertEquals("Selected", AccessibilityNodeInfo().also { activity.findViewById<Button>(R.id.mode_group).onInitializeAccessibilityNodeInfo(it) }.stateDescription?.toString())
            }
        }
    }

    @Test
    fun aResultRowIsAtLeast48DpTall() {
        launch<NewChatActivity>().use { screen ->
            onView(withId(R.id.query)).perform(replaceText("Example"), closeSoftKeyboard())
            onView(withId(R.id.search)).perform(click())
            shows("Ann Example")
            screen.onActivity { activity ->
                val list = activity.findViewById<ListView>(R.id.results)
                val touch = 48 * activity.resources.displayMetrics.density - 1
                assertTrue(list.childCount > 0)
                for (i in 0 until list.childCount) assertTrue("row $i is ${list.getChildAt(i).height}px", list.getChildAt(i).height >= touch)
            }
        }
    }
}
