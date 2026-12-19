package dev.quemachine.unifiedmessenger

import android.content.res.Configuration
import android.util.TypedValue
import android.widget.ListView
import android.widget.TextView
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.hamcrest.Matchers.containsString
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The scheduled screen on the tokens. */
class ScheduledLookTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "hello there", 1000)
    }

    @Before fun start() {
        AppSettings(context).clear()
        AppSettings(context).accent = 0xFF6D3FBF.toInt()
        fake.scheduledRows.add(
            JSONObject().put("id", "a").put("network", "messenger").put("chatID", "c1").put("body", "later one")
                .put("sendAtMS", System.currentTimeMillis() + 7_200_000).put("state", "scheduled").put("detail", "").put("notified", false),
        )
        useFake(fake)
    }

    @After fun stop() {
        AppSettings(context).clear()
        Engine.reset()
    }

    private val night get() = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private fun palette() = LookChoices.resolved(AppSettings(context), night)

    @Test
    fun theTitleIsAHeadingOnTheTypeScaleAndTheRowsAreReadableAndTall() {
        launch<ScheduledActivity>().use { screen ->
            shows("Scheduled messages")
            eventually { onView(withText(containsString("later one"))) }
            screen.onActivity { activity ->
                ScreenRules.check(activity.window.decorView)
                val title = ScreenRules.views(activity.window.decorView).filterIsInstance<TextView>().first { it.text == "Scheduled messages" }
                assertEquals(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 20f, activity.resources.displayMetrics), title.textSize, 0.5f)
                assertTrue(title.isAccessibilityHeading)
                val list = activity.findViewById<ListView>(R.id.scheduled)
                assertTrue(list.childCount > 0)
                val row = list.getChildAt(0) as TextView
                assertTrue(row.height >= 48 * activity.resources.displayMetrics.density)
                assertEquals(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 16f, activity.resources.displayMetrics), row.textSize, 0.5f)
                assertEquals(palette().onSurface, row.currentTextColor)
                // the name of the chat leads in bold, the rest follows, as words
                assertTrue(row.text.startsWith("Bob Example on Messenger\n"))
                val bold = (row.text as android.text.Spanned).getSpans(0, 5, android.text.style.StyleSpan::class.java)
                assertTrue(bold.any { it.style == android.graphics.Typeface.BOLD })
            }
        }
    }

    @Test
    fun aHaltedEngineIsToldHereToo() {
        launch<ScheduledActivity>().use { screen ->
            shows("Scheduled messages")
            fake.halt("meta-block")
            eventually {
                screen.onActivity { activity ->
                    val halt = activity.findViewById<TextView>(R.id.halt)
                    assertTrue(halt.text.toString(), halt.text.startsWith("Stopped: meta-block."))
                    assertTrue(halt.isShown)
                }
            }
        }
    }

    @Test
    fun theRowMenuIsOnThePalette() {
        launch<ScheduledActivity>().use {
            eventually { onView(withText(containsString("later one"))).perform(click()) }
            shows("Send now")
            eventually {
                val p = palette()
                var found: android.view.View? = null
                onView(withText("Send now")).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(object : androidx.test.espresso.ViewAction {
                    override fun getConstraints() = org.hamcrest.Matchers.any(android.view.View::class.java)
                    override fun getDescription() = "capture"
                    override fun perform(uiController: androidx.test.espresso.UiController, view: android.view.View) { found = view }
                })
                val item = found as TextView
                assertEquals(p.onSurface, item.currentTextColor)
                assertTrue(item.height >= 48 * item.resources.displayMetrics.density - 1)
            }
            onView(withText("Send now")).perform(click())
        }
    }
}
