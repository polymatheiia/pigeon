package dev.quemachine.unifiedmessenger

import android.widget.FrameLayout
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.hamcrest.Matchers.not
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

/** The forms of the login, put on the log screen: the login screen stays shut. */
class StepFormTest {
    @get:Rule val permission = notifications()

    private val answers = mutableListOf<Map<String, String>>()

    private fun showForm(field: Field, instructions: String): ActivityScenario<LogActivity> {
        useFake(FakeEngineApi())
        val step = Step("user_input", instructions, "", "", "", emptyList(), listOf(field))
        return launch<LogActivity>().onActivity { activity ->
            activity.setContentView(FrameLayout(activity).apply {
                setPadding(0, 300, 0, 0)
                addView(stepForm(activity, step) { answers.add(it) })
            })
        }
    }

    @Test
    fun theChoiceSendsOneAnswer() {
        showForm(Field("history", "History", listOf("restore", "skip")), "Restore history?").use {
            shows("Restore history?")
            onView(withText("Restore")).perform(click())
            onView(withText("Skip")).check(matches(not(isEnabled())))
            assertEquals(listOf(mapOf("history" to "restore")), answers)
        }
    }

    @Test
    fun thePINNeedsSixDigitsAndGoesOnce() {
        showForm(Field("pin", "PIN", emptyList()), "2 attempts left").use {
            shows("2 attempts left")
            onView(withId(R.id.pin)).perform(replaceText("12345"))
            onView(withText("Submit PIN")).check(matches(not(isEnabled())))
            onView(withId(R.id.pin)).perform(replaceText("739184"))
            onView(withText("Submit PIN")).perform(click())
            onView(withText("Submit PIN")).check(matches(not(isEnabled())))
            onView(withId(R.id.pin)).check(matches(withText("")))
            assertEquals(listOf(mapOf("pin" to "739184")), answers)
        }
    }

    @Test
    fun thePINCanBeSkipped() {
        showForm(Field("pin", "PIN", emptyList()), "Enter your PIN").use {
            onView(withText("Skip history")).perform(click())
            assertEquals(listOf(mapOf("history" to "skip")), answers)
        }
    }
}
