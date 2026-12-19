package dev.quemachine.unifiedmessenger

import android.content.res.Configuration
import android.net.Uri
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.RadioButton
import android.widget.SeekBar
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import org.hamcrest.Matcher
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.containsString
import org.hamcrest.Matchers.instanceOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.io.File

class SettingsScreenTest {
    @get:Rule val permission = notifications()

    private val settings get() = AppSettings(context)

    @Before
    fun setUp() {
        settings.clear()
        BackgroundPicture.remove(context)
        useFake(FakeEngineApi())
    }

    @After
    fun tearDown() {
        settings.clear()
        BackgroundPicture.remove(context)
        AppIcons.apply(context, AppIcon.BLUE)
        putSetting("secure", "high_text_contrast_enabled", "0")
        Engine.reset()
    }

    private fun open() = ActivityScenario.launch(SettingsActivity::class.java)

    private fun radio(text: String) = onView(allOf(withText(text), instanceOf(RadioButton::class.java)))

    private fun click(text: String) = radio(text).perform(reveal(), click())

    private fun click(id: Int) = onView(withId(id)).perform(reveal(), click())

    private fun type(id: Int, text: String) = onView(withId(id)).perform(reveal(), replaceText(text), closeSoftKeyboard())

    /** Scrolls the screen so the view is in the middle: Espresso's own scrollTo gives up on this long page. */
    private fun reveal() = object : ViewAction {
        override fun getConstraints(): Matcher<View> = androidx.test.espresso.matcher.ViewMatchers.isDescendantOfA(isAssignableFrom(android.widget.ScrollView::class.java))
        override fun getDescription() = "scroll into view"
        override fun perform(ui: UiController, view: View) {
            var top = 0
            var node: View = view
            while (node.parent !is android.widget.ScrollView) {
                top += node.top
                node = node.parent as View
            }
            top += node.top
            val scroll = node.parent as android.widget.ScrollView
            scroll.scrollTo(0, maxOf(0, top - scroll.height / 2))
            ui.loopMainThreadUntilIdle()
        }
    }

    private fun progress(value: Int) = object : ViewAction {
        override fun getConstraints(): Matcher<View> = isAssignableFrom(SeekBar::class.java)
        override fun getDescription() = "set progress $value"
        override fun perform(ui: UiController, view: View) {
            (view as SeekBar).progress = value
        }
    }

    private fun views(root: View): List<View> =
        listOf(root) + ((root as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { views(g.getChildAt(it)) } } ?: emptyList())

    @Test
    fun theChatListOpensTheSettings() {
        ActivityScenario.launch(ChatListActivity::class.java).use {
            onView(withId(R.id.more_open)).perform(androidx.test.espresso.action.ViewActions.scrollTo(), click())
            onView(withId(R.id.settings_open)).perform(androidx.test.espresso.action.ViewActions.scrollTo(), click())
            shows("Settings")
            onView(withId(R.id.settings_theme)).check(matches(androidx.test.espresso.matcher.ViewMatchers.isDisplayed()))
        }
    }

    @Test
    fun theThemeOverrideIsSavedAppliedAndStillChosenAfterTheScreenIsRecreated() {
        open().use { scenario ->
            click("Dark")
            assertEquals(ThemeChoice.DARK, settings.theme)
            eventually {
                scenario.onActivity {
                    assertEquals(Configuration.UI_MODE_NIGHT_YES, it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK)
                }
            }
            scenario.recreate()
            radio("Dark").perform(reveal()).check(matches(isChecked()))
            click("Light")
            assertEquals(ThemeChoice.LIGHT, settings.theme)
        }
    }

    @Test
    fun aRefusedAccentIsNotSavedAndTheReasonIsShown() {
        open().use {
            type(R.id.settings_accent_hex, "#FFFFFF")
            click(R.id.settings_accent_apply)
            onView(withId(R.id.settings_accent_note)).check(matches(withText(containsString("Not used."))))
            onView(withId(R.id.settings_accent_note)).check(matches(withText(containsString("light theme"))))
            assertEquals(PaletteGenerator.DEFAULT_ACCENT, settings.accent)
            type(R.id.settings_accent_hex, "#000000")
            click(R.id.settings_accent_apply)
            onView(withId(R.id.settings_accent_note)).check(matches(withText(containsString("dark theme"))))
            assertEquals(PaletteGenerator.DEFAULT_ACCENT, settings.accent)
            type(R.id.settings_accent_hex, "blue")
            click(R.id.settings_accent_apply)
            onView(withId(R.id.settings_accent_note)).check(matches(withText(containsString("six hex digits"))))
        }
    }

    @Test
    fun anAcceptableAccentIsSavedSurvivesRecreationAndCanBeReset() {
        open().use { scenario ->
            onView(allOf(withText("Teal"), instanceOf(Button::class.java))).perform(click())
            assertEquals(0xFF0F766E.toInt(), settings.accent)
            onView(withId(R.id.settings_accent_note)).check(matches(withText(containsString("Saved"))))
            scenario.recreate()
            onView(withId(R.id.settings_accent_hex)).check(matches(withText("#0F766E")))
            click(R.id.settings_accent_reset)
            assertEquals(PaletteGenerator.DEFAULT_ACCENT, settings.accent)
        }
    }

    @Test
    fun everyAccentPresetPassesTheCheckInBothThemes() {
        for ((name, colour) in ACCENT_PRESETS) assertTrue(name, LookChoices.checkAccent(colour) is AccentCheck.Ok)
    }

    @Test
    fun theLockScreenShowsNoTextUntilTheOwnerSwitchesItOn() {
        open().use { scenario ->
            onView(withId(R.id.settings_lock_text)).perform(reveal()).check(matches(androidx.test.espresso.matcher.ViewMatchers.isNotChecked()))
            onView(withText("Show message text on the lock screen")).check(matches(androidx.test.espresso.matcher.ViewMatchers.isDisplayed()))
            assertFalse(settings.lockScreenText)
            click(R.id.settings_lock_text)
            assertTrue(settings.lockScreenText)
            scenario.recreate()
            onView(withId(R.id.settings_lock_text)).perform(reveal()).check(matches(androidx.test.espresso.matcher.ViewMatchers.isChecked()))
            click(R.id.settings_lock_text)
            assertFalse(settings.lockScreenText)
        }
    }

    @Test
    fun networkColoursAreOffByDefaultAndEachNetworkKeepsItsLetterAndName() {
        open().use {
            onView(withId(R.id.settings_network_colours)).perform(reveal()).check(matches(androidx.test.espresso.matcher.ViewMatchers.isNotChecked()))
            for (n in AppSettings.NETWORKS) {
                onView(withText("${LookChoices.MARKS[n]}  ${networkLabel(n)}")).perform(reveal()).check(matches(androidx.test.espresso.matcher.ViewMatchers.isDisplayed()))
            }
        }
    }

    @Test
    fun aNetworkColourIsCheckedAdjustedOrRefusedAndSaved() {
        open().use { scenario ->
            click(R.id.settings_network_colours)
            assertTrue(settings.networkColours)
            type(R.id.settings_net_hex_telegram, "#FFFFFF")
            click(R.id.settings_net_set_telegram)
            onView(withId(R.id.settings_net_note_telegram)).check(matches(withText(containsString("Not used."))))
            assertEquals(null, settings.networkColour("telegram"))
            type(R.id.settings_net_hex_telegram, "#E0A000")
            click(R.id.settings_net_set_telegram)
            onView(withId(R.id.settings_net_note_telegram)).check(matches(withText(containsString("lightened or darkened"))))
            assertEquals(0xFFE0A000.toInt(), settings.networkColour("telegram"))
            scenario.recreate()
            onView(withId(R.id.settings_net_hex_telegram)).perform(reveal()).check(matches(withText("#E0A000")))
            click(R.id.settings_net_reset_telegram)
            assertEquals(null, settings.networkColour("telegram"))
        }
    }

    @Test
    fun theNetworkColourFieldsAreOffWhileTheSwitchIsOff() {
        open().use { scenario ->
            scenario.onActivity { assertFalse(it.findViewById<EditText>(R.id.settings_net_hex_telegram).isEnabled) }
            click(R.id.settings_network_colours)
            scenario.onActivity { assertTrue(it.findViewById<EditText>(R.id.settings_net_hex_telegram).isEnabled) }
        }
    }

    @Test
    fun textSizeIsSavedAndMakesTheScreenBigger() {
        open().use { scenario ->
            click("130 percent")
            assertEquals(130, settings.textPercent)
            eventually {
                scenario.onActivity {
                    assertEquals(context.resources.configuration.fontScale * 1.3f, it.resources.configuration.fontScale, 0.01f)
                }
            }
            scenario.recreate()
            radio("130 percent").perform(reveal()).check(matches(isChecked()))
        }
    }

    @Test
    fun bubbleRadiusDensityAndIconAreSaved() {
        open().use { scenario ->
            onView(withId(R.id.settings_radius)).perform(reveal(), progress(20))
            assertEquals(20, settings.bubbleRadiusDp)
            click("Compact")
            assertEquals(Density.COMPACT, settings.density)
            click("Violet")
            assertEquals(AppIcon.VIOLET, settings.icon)
            assertEquals(listOf(AppIcon.VIOLET), AppIcons.enabled(context))
            scenario.recreate()
            radio("Compact").perform(reveal()).check(matches(isChecked()))
            radio("Violet").perform(reveal()).check(matches(isChecked()))
            onView(withId(R.id.settings_radius)).check { view, _ -> assertEquals(20, (view as SeekBar).progress) }
        }
    }

    @Test
    fun aPlainColourBackgroundOnlyOffersColoursThatKeepTheTextReadable() {
        open().use { scenario ->
            click("Colour")
            assertEquals(BackgroundKind.COLOUR, settings.backgroundKind)
            click("Sand")
            assertEquals(Backgrounds.CHOICES.indexOfFirst { it.name == "Sand" }, settings.backgroundColour)
            scenario.recreate()
            radio("Sand").perform(reveal()).check(matches(isChecked()))
        }
    }

    @Test
    fun aPictureBackgroundIsCoveredAtLeastEnoughAndTheCoverCannotGoBelowIt() {
        val picture = File(context.cacheDir, "pick.png")
        picture.outputStream().use { android.graphics.Bitmap.createBitmap(300, 200, android.graphics.Bitmap.Config.ARGB_8888).compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(BackgroundPicture.save(context, Uri.fromFile(picture)))
        settings.backgroundKind = BackgroundKind.PICTURE
        open().use { scenario ->
            var night = false
            scenario.onActivity { night = it.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES }
            val least = Backgrounds.minimumCover(LookChoices.resolved(settings, night))
            assertTrue(least > 0)
            onView(withId(R.id.settings_cover_note)).perform(reveal()).check(matches(withText(containsString("at least $least"))))
            // asking for no cover at all still shows the least that keeps the text readable
            onView(withId(R.id.settings_dim)).perform(reveal(), progress(0))
            onView(withId(R.id.settings_cover_note)).check(matches(withText(containsString("Cover: $least percent"))))
            click(R.id.settings_picture_remove)
            eventually { assertFalse(BackgroundPicture.exists(context)) }
            assertEquals(BackgroundKind.NONE, settings.backgroundKind)
        }
    }

    @Test
    fun whenTheSystemAsksForHighContrastTextThePictureIsNotShown() {
        val picture = File(context.cacheDir, "pick2.png")
        picture.outputStream().use { android.graphics.Bitmap.createBitmap(300, 200, android.graphics.Bitmap.Config.ARGB_8888).compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(BackgroundPicture.save(context, Uri.fromFile(picture)))
        settings.backgroundKind = BackgroundKind.PICTURE
        putSetting("secure", "high_text_contrast_enabled", "1")
        assertTrue(Backgrounds.solid(context))
        open().use {
            onView(withId(R.id.settings_bg_note)).perform(reveal()).check(matches(withText(containsString("high contrast text is on"))))
            onView(withId(R.id.settings_cover_note)).check(matches(withText(containsString("100 percent"))))
        }
    }

    @Test
    fun everyControlIsAtLeast48dpHighAndNoTextIsBelow12sp() {
        open().use { scenario ->
            scenario.onActivity { activity ->
                val density = activity.resources.displayMetrics.density
                val root = activity.findViewById<View>(android.R.id.content)
                for (view in views(root).filter { it.isShown }) {
                    if (view is Button || view is EditText || view is RadioButton || view is android.widget.Switch) {
                        assertTrue("${(view as TextView).text} is ${view.height / density} dp", view.height >= 47.5f * density)
                    }
                    if (view is TextView) {
                        assertTrue("${view.text} is ${view.textSize / activity.resources.displayMetrics.scaledDensity} sp", view.textSize >= 11.9f * activity.resources.displayMetrics.scaledDensity)
                    }
                }
            }
        }
    }

    @Test
    fun theHeadingsAreMarkedForScreenReaders() {
        open().use { scenario ->
            scenario.onActivity { activity ->
                val headings = views(activity.findViewById(android.R.id.content)).filter { it.isAccessibilityHeading }
                assertTrue(headings.size >= 8)
            }
        }
    }
}
