package dev.polymatheiia.pigeon

import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.Switch
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Each area of the settings screen built alone, into a column of its own, and driven without the rest of the screen. */
class SettingsSectionsTest {
    @get:Rule val permission = notifications()

    private val settings get() = AppSettings(context)

    @Before fun setUp() {
        settings.clear()
        useFake(FakeEngineApi())
    }

    @After fun tearDown() {
        settings.clear()
        Engine.reset()
    }

    private fun alone(block: (SettingsKit, LinearLayout) -> Unit) {
        // Any screen of ours is a host: the kit needs one for its look and its resources.
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            scenario.onActivity { block(SettingsKit(it), LinearLayout(it).apply { orientation = LinearLayout.VERTICAL }) }
        }
    }

    private fun all(view: View): List<View> = listOf(view) + ((view as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { all(g.getChildAt(it)) } } ?: emptyList())
    private inline fun <reified T : View> LinearLayout.find(id: Int) = all(this).filterIsInstance<T>().first { it.id == id }
    private fun LinearLayout.radio(text: String) = all(this).filterIsInstance<RadioButton>().first { it.text == text }

    @Test
    fun theTopSectionSaysHowManyAccountsWantTheOwner() {
        alone { kit, column ->
            val top = TopSection(kit).apply { build(column) }
            val button = column.find<TextView>(R.id.accounts_open)
            val battery = column.find<View>(R.id.allow_background)
            fun state(vararg items: NetworkItem, allowed: Boolean = false) = NetworksState(items.toList(), emptyMap(), emptySet(), allowed)
            val fine = NetworkItem("messenger", "Messenger", SourceState(), loggedIn = true)
            val out = NetworkItem("whatsapp1", "WhatsApp 1", SourceState(), loggedIn = false)
            top.show(state(fine))
            assertEquals("Accounts", button.text.toString())
            assertEquals(View.VISIBLE, battery.visibility)
            top.show(state(fine, out, allowed = true))
            assertEquals("Accounts (1 needs attention)", button.text.toString())
            assertEquals(View.GONE, battery.visibility)
        }
    }

    @Test
    fun everyPresetShowsItsColourBesideItsName() {
        alone { kit, column ->
            AccentSection(kit, settings) {}.apply { build(column); refresh() }
            for ((name, colour) in ACCENT_PRESETS) {
                val button = all(column).filterIsInstance<android.widget.Button>().first { it.text.toString() == name }
                val sample = button.compoundDrawablesRelative[0]
                assertTrue("$name has no sample", sample != null)
                val size = sample.bounds.width()
                assertTrue("$name: $size px", size >= Ui.dp(kit.screen, 12))
                val drawn = android.graphics.Bitmap.createBitmap(size, size, android.graphics.Bitmap.Config.ARGB_8888)
                sample.draw(android.graphics.Canvas(drawn))
                assertEquals(name, colourText(colour), colourText(drawn.getPixel(size / 2, size / 2)))
            }
        }
    }

    @Test
    fun theAccentSectionRefusesWhatCannotBeReadAndTellsTheScreenWhenOneIsSaved() {
        alone { kit, column ->
            var saved = 0
            AccentSection(kit, settings) { saved++ }.apply { build(column); refresh() }
            val hex = column.find<EditText>(R.id.settings_accent_hex)
            val note = column.find<TextView>(R.id.settings_accent_note)
            hex.setText("#FFFFFF")
            column.find<View>(R.id.settings_accent_apply).performClick()
            assertTrue(note.text.toString(), note.text.startsWith("Not used."))
            assertEquals(0, saved)
            assertEquals(PaletteGenerator.DEFAULT_ACCENT and 0xFFFFFF, settings.accent and 0xFFFFFF)
            hex.setText("#0F766E")
            column.find<View>(R.id.settings_accent_apply).performClick()
            assertEquals(1, saved)
            assertEquals(0xFF0F766E.toInt() and 0xFFFFFF, settings.accent and 0xFFFFFF)
            column.find<View>(R.id.settings_accent_reset).performClick()
            assertEquals(2, saved)
            assertEquals("#" + "%06X".format(PaletteGenerator.DEFAULT_ACCENT and 0xFFFFFF), hex.text.toString())
            assertTrue(column.find<TextView>(R.id.settings_accent_preview).text.startsWith("Preview in the"))
        }
    }

    @Test
    fun theNetworkColoursSectionIsOffUntilSwitchedOnAndChecksEachColour() {
        alone { kit, column ->
            NetworkColoursSection(kit, settings).apply { build(column); refresh() }
            assertFalse(column.find<View>(R.id.settings_net_set_telegram).isEnabled)
            column.find<Switch>(R.id.settings_network_colours).isChecked = true
            assertTrue(settings.networkColours)
            assertTrue(column.find<View>(R.id.settings_net_set_telegram).isEnabled)
            val hex = column.find<EditText>(R.id.settings_net_hex_telegram)
            val note = column.find<TextView>(R.id.settings_net_note_telegram)
            hex.setText("#FFFFFF")
            column.find<View>(R.id.settings_net_set_telegram).performClick()
            assertTrue(note.text.toString(), note.text.startsWith("Not used."))
            assertEquals(null, settings.networkColour("telegram"))
            hex.setText("nonsense")
            column.find<View>(R.id.settings_net_set_telegram).performClick()
            assertEquals("Type six hex digits, like #1D668B.", note.text.toString())
            column.find<View>(R.id.settings_net_reset_telegram).performClick()
            assertEquals("Using the generated colour.", note.text.toString())
            assertEquals("", hex.text.toString())
        }
    }

    @Test
    fun theBackgroundSectionOffersWhatIsReadableAndRemembersTheKind() {
        alone { kit, column ->
            BackgroundSection(kit, settings, {}, {}).apply { build(column); refresh() }
            column.radio("Picture").performClick()
            assertEquals(BackgroundKind.PICTURE, settings.backgroundKind)
            assertEquals("No picture chosen yet.", column.find<TextView>(R.id.settings_bg_note).text.toString())
            assertEquals(View.VISIBLE, (column.find<View>(R.id.settings_picture_choose).parent as View).visibility)
            column.radio("Plain").performClick()
            assertEquals(BackgroundKind.NONE, settings.backgroundKind)
            assertEquals(View.GONE, column.find<View>(R.id.settings_picture_choose).let { (it.parent as View).visibility })
        }
    }

    @Test
    fun theSmallSectionsSaveTheirChoiceAndAskTheScreenToStartAgainWhereTheyMust() {
        alone { kit, column ->
            var restarts = 0
            ThemeSection(kit, settings) { restarts++ }.build(column)
            TextSizeSection(kit, settings) { restarts++ }.build(column)
            DensitySection(kit, settings).build(column)
            LockScreenSection(kit, settings).build(column)
            column.radio(ThemeChoice.DARK.label).performClick()
            assertEquals(ThemeChoice.DARK, settings.theme)
            column.radio("115 percent").performClick()
            assertEquals(115, settings.textPercent)
            assertEquals(2, restarts)
            column.radio(Density.SPACIOUS.label).performClick()
            assertEquals(Density.SPACIOUS, settings.density)
            column.find<Switch>(R.id.settings_lock_text).isChecked = true
            assertTrue(settings.lockScreenText)
        }
    }

    @Test
    fun theBubbleSectionTellsWhatElseShowsTheCornersWhenTheyChange() {
        alone { kit, column ->
            var changed = 0
            BubbleSection(kit, settings) { changed++ }.build(column)
            column.find<android.widget.SeekBar>(R.id.settings_radius).progress = 7
            assertEquals(7, settings.bubbleRadiusDp)
            assertTrue(changed > 0)
            assertEquals("7 dp corners", all(column).filterIsInstance<TextView>().first { it.text.endsWith("corners") }.text.toString())
        }
    }
}
