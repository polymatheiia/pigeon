package dev.polymatheiia.pigeon

import android.app.NotificationManager
import android.content.res.Configuration
import android.util.TypedValue
import android.widget.Button
import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The suggestions and the link picker on the tokens, with the owner's accent. */
class SuggestionsLookTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Anna")
        add("c1", "m1", "see you at six?", 2000)
        addChat("c2", "Bob")
        add("c2", "m9", "hi", 500)
    }
    private val other = FakeSource().apply {
        addChat("f1", "Anna")
        addStored("f1", "f-m1", "running late", 3000)
    }

    @Before fun start() {
        context.getSystemService(NotificationManager::class.java).cancelAll()
        AppSettings(context).clear()
        AppSettings(context).accent = 0xFFB45309.toInt()
        useFake(fake, other)
        fake.linkChat("fake", "f1", false)
        fake.personOf("messenger", "c1")
    }

    @After fun stop() {
        AppSettings(context).clear()
        Engine.reset()
    }

    private val night get() = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private fun palette() = LookChoices.resolved(AppSettings(context), night)
    private fun sp(activity: android.app.Activity, v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, activity.resources.displayMetrics)

    @Test
    fun theSuggestionRowIsOnTheTokensAndItsButtonsAreOnTheAccent() {
        launch<SuggestionsActivity>().use { screen ->
            shows("Same name")
            screen.onActivity { activity ->
                ScreenRules.check(activity.window.decorView)
                assertEquals(palette().accent, ScreenRules.fillOf(activity.findViewById<Button>(R.id.link)))
                assertEquals("Same person", activity.findViewById<Button>(R.id.link).text.toString())
                assertEquals(sp(activity, 16f), activity.findViewById<TextView>(R.id.side_a).textSize, 0.5f)
                assertEquals(sp(activity, 13f), activity.findViewById<TextView>(R.id.reason).textSize, 0.5f)
                assertEquals(Look.Kind.TEXT, activity.look.kindOf(activity.findViewById(R.id.dismiss)))
                val dismiss = activity.findViewById<Button>(R.id.dismiss)
                assertTrue(PaletteGenerator.contrast(dismiss.textColors.defaultColor, palette().surface) >= PaletteGenerator.TEXT)
            }
        }
    }

    @Test
    fun aSideWithoutAPictureShowsItsInitial() {
        launch<SuggestionsActivity>().use { screen ->
            shows("Same name")
            screen.onActivity { activity ->
                for (id in listOf(R.id.picture_a, R.id.picture_b)) {
                    val picture = activity.findViewById<android.widget.ImageView>(id)
                    assertEquals(android.view.View.VISIBLE, picture.visibility)
                    assertEquals("A", (picture.drawable as? InitialDrawable)?.letter)
                    assertTrue("round, as in the chat list", picture.clipToOutline)
                }
            }
        }
    }

    @Test
    fun theConfirmDialogIsOnThePaletteAndItsWordsAreStillThere() {
        launch<SuggestionsActivity>().use { screen ->
            shows("Same name")
            onView(withId(R.id.link)).perform(click())
            shows("Link")
            eventually {
                val p = palette()
                val button = dialogButton("Link")
                assertTrue(PaletteGenerator.contrast(button.textColors.defaultColor, p.surfaceContainerHigh) >= PaletteGenerator.TEXT)
                assertEquals(Ui.textOn(p, p.surfaceContainerHigh), button.textColors.defaultColor)
                assertTrue(button.height >= 48 * button.resources.displayMetrics.density - 1)
            }
            onView(withText("Cancel")).perform(click())
        }
    }

    private fun dialogButton(text: String): Button {
        var found: android.view.View? = null
        onView(withText(text)).inRoot(androidx.test.espresso.matcher.RootMatchers.isDialog()).perform(object : androidx.test.espresso.ViewAction {
            override fun getConstraints() = org.hamcrest.Matchers.any(android.view.View::class.java)
            override fun getDescription() = "capture"
            override fun perform(uiController: androidx.test.espresso.UiController, view: android.view.View) { found = view }
        })
        return found as Button
    }

    @Test
    fun theLinkPickerRowsAreOnTheTokens() {
        ActivityScenario.launch<LinkActivity>(LinkActivity.intent(context, ChatKey("messenger", "c1"), "Anna")).use { screen ->
            shows("Bob")
            screen.onActivity { activity ->
                ScreenRules.check(activity.window.decorView)
                val list = activity.findViewById<ListView>(R.id.list)
                val touch = 48 * activity.resources.displayMetrics.density - 1
                assertTrue(list.childCount > 0)
                for (i in 0 until list.childCount) {
                    val row = list.getChildAt(i)
                    assertTrue(row.height >= touch)
                    assertEquals(sp(activity, 16f), row.findViewById<TextView>(android.R.id.text1).textSize, 0.5f)
                    assertEquals(sp(activity, 14f), row.findViewById<TextView>(android.R.id.text2).textSize, 0.5f)
                }
            }
        }
    }
}
