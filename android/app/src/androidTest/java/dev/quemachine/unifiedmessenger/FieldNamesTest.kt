package dev.quemachine.unifiedmessenger

import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.hamcrest.Matchers.containsString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** A field a screen builds in code has a label that stays when the owner types, as the layouts' fields do. */
class FieldNamesTest {
    @get:Rule val permission = notifications()

    private val realPicker = TimePick.picker

    @Before fun start() {
        TimePick.picker = { _, _, done -> done(System.currentTimeMillis() + 3_600_000) }
    }

    @After fun stop() {
        TimePick.picker = realPicker
        Engine.reset()
    }

    private fun labelOf(field: View): String? =
        ScreenRules.views(field.rootView).filterIsInstance<TextView>().firstOrNull { it.labelFor == field.id && it !is EditText }?.text?.toString()

    private fun fieldLabelInDialog(): String? {
        var found: String? = null
        onView(isAssignableFrom(EditText::class.java)).inRoot(isDialog()).check { view, missing ->
            if (missing != null) throw missing
            found = labelOf(view)
        }
        return found
    }

    @Test
    fun theEditOfAScheduledMessageNamesItsField() {
        val fake = FakeEngineApi().apply { addChat("c1", "Bob Example") }
        fake.scheduledRows.add(
            JSONObject().put("id", "a").put("network", "messenger").put("chatID", "c1").put("body", "edit me")
                .put("sendAtMS", System.currentTimeMillis() + 3_600_000).put("state", "scheduled").put("detail", "").put("notified", false),
        )
        useFake(fake)
        launch<ScheduledActivity>().use {
            eventually { onView(withText(containsString("edit me"))).perform(click()) }
            eventually { onView(withText("Edit")).perform(click()) }
            eventually { assertEquals("Message", fieldLabelInDialog()) }
        }
    }

    @Test
    fun theTypedNameOfAPersonNamesItsField() {
        val fake = FakeEngineApi().apply {
            addChat("c1", "Anna")
            add("c1", "m1", "see you at six?", 2000)
        }
        val other = FakeSource().apply {
            addChat("f1", "Anna")
            addStored("f1", "f-m1", "running late", 3000)
        }
        useFake(fake, other)
        fake.linkChat("fake", "f1", false)
        fake.personOf("messenger", "c1")
        fake.linkChats("messenger", "c1", "fake", "f1")
        launch<ChatListActivity>().use {
            shows("Anna")
            onView(withText("Anna")).perform(click())
            eventually { onView(withId(R.id.target)).check(matches(withEffectiveVisibility(Visibility.VISIBLE))) }
            onView(withId(R.id.more)).perform(click())
            onView(withText("Choose name")).perform(click())
            onView(withText("Typed name")).perform(click())
            eventually { assertEquals("Name", fieldLabelInDialog()) }
        }
    }

    @Test
    fun thePinFieldIsNamed() {
        val fake = FakeEngineApi().apply {
            isLoggedIn = false
            hasHistory = false
        }
        fake.loginSteps.add {
            JSONObject().put("type", "user_input").put("id", "pin").put("instructions", "Enter your PIN").put("url", "")
                .put("userAgent", "").put("waitForURLPattern", "").put("cookies", JSONArray())
                .put("fields", JSONArray().put(JSONObject().put("id", "pin").put("name", "pin").put("type", "").put("pattern", "").put("options", JSONArray())))
                .toString()
        }
        useFake(fake)
        launch<LoginActivity>().use { screen ->
            shows("Submit PIN")
            screen.onActivity { activity -> assertEquals("PIN", labelOf(activity.findViewById(R.id.pin))) }
        }
    }
}
