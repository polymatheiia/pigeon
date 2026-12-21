package dev.polymatheiia.pigeon

import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The chat list's rows and sections as the screen draws them, on the owner's look settings. */
class ChatListRowScreenTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example", unread = true)
        add("c1", "m1", "hello there", System.currentTimeMillis() - 60_000)
        addChat("c2", "Dan Example", muted = true)
        add("c2", "m2", "newest", System.currentTimeMillis() - 120_000)
    }

    @Before fun start() {
        AppSettings(context).clear()
        useFake(fake)
    }

    @After fun stop() {
        AppSettings(context).clear()
        Engine.reset()
    }

    private fun ActivityScenario<ChatListActivity>.rowOf(name: String): View {
        var found: View? = null
        eventually {
            onActivity { activity ->
                val list = activity.findViewById<ListView>(R.id.chats)
                found = (0 until list.childCount).map { list.getChildAt(it) }.firstOrNull { row ->
                    row.findViewById<TextView>(R.id.name)?.text == name
                }
            }
            check(found != null) { "no row for $name" }
        }
        return found!!
    }

    private fun View.text(id: Int) = findViewById<TextView>(id)

    private fun texts(view: View): List<TextView> =
        if (view is TextView) listOf(view) else if (view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) } else emptyList()

    private fun palette(dark: Boolean = false) = LookChoices.resolved(AppSettings(context), dark)

    private val night get() = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    @Test
    fun aRowSaysUnreadAndMutedInWordsAndTheTimeInTabularDigits() {
        launch<ChatListActivity>().use { screen ->
            val bob = screen.rowOf("Bob Example")
            eventually { assertEquals(listOf("Unread"), texts(bob.findViewById(R.id.badges)).map { it.text.toString() }) }
            assertEquals(listOf("Muted"), texts(screen.rowOf("Dan Example").findViewById(R.id.badges)).map { it.text.toString() })
            val time = bob.text(R.id.time)
            assertTrue(time.text.isNotEmpty())
            assertTrue(time.fontFeatureSettings.orEmpty().contains("tnum"))
        }
    }

    @Test
    fun everyTextOfARowIsAtLeastTwelveSpAndTheRowAFingerHigh() {
        launch<ChatListActivity>().use { screen ->
            val row = screen.rowOf("Bob Example")
            val metrics = row.resources.displayMetrics
            for (view in texts(row).filter { it.visibility == View.VISIBLE }) {
                assertTrue("${view.text}: ${view.textSize}", view.textSize >= android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 12f, metrics) - 0.5f)
            }
            assertTrue(row.height >= 48 * metrics.density)
        }
    }

    @Test
    fun theNetworkIsAMarkWhoseNameIsSaidNotPrinted() {
        launch<ChatListActivity>().use { screen ->
            val network = screen.rowOf("Bob Example").text(R.id.network)
            assertEquals("", network.text.toString())
            assertEquals("Messenger", network.contentDescription.toString())
            assertTrue(network.compoundDrawablesRelative[0] != null)
        }
    }

    @Test
    fun theUnreadBadgeTakesTheAccentTheOwnerChose() {
        AppSettings(context).accent = 0xFF0F766E.toInt()
        launch<ChatListActivity>().use { screen ->
            val badge = texts(screen.rowOf("Bob Example").findViewById(R.id.badges)).single()
            eventually { assertEquals(palette(night).accent, ((badge.background) as GradientDrawable).color!!.defaultColor) }
            assertEquals(palette(night).onAccent, badge.currentTextColor)
            assertNotEquals(PaletteGenerator.DEFAULT_ACCENT, palette(night).accent)
        }
    }

    @Test
    fun networkColoursShowOnTheMarkOnlyWhenSwitchedOn() {
        launch<ChatListActivity>().use { screen ->
            val off = screen.rowOf("Bob Example").text(R.id.network).compoundDrawablesRelative[0] as MarksDrawable
            assertEquals(listOf<Int?>(null), off.colours)
        }
        AppSettings(context).networkColours = true
        launch<ChatListActivity>().use { screen ->
            val on = screen.rowOf("Bob Example").text(R.id.network).compoundDrawablesRelative[0] as MarksDrawable
            assertEquals(listOf<Int?>(palette(night).networkMessenger), on.colours)
        }
    }

    @Test
    fun densityChangesTheRowHeight() {
        fun height(density: Density): Int {
            AppSettings(context).density = density
            return launch<ChatListActivity>().use { screen -> screen.rowOf("Bob Example").minimumHeight }
        }
        val compact = height(Density.COMPACT)
        val comfortable = height(Density.COMFORTABLE)
        val spacious = height(Density.SPACIOUS)
        assertTrue("$compact $comfortable $spacious", compact < comfortable && comfortable < spacious)
    }

    private fun ActivityScenario<ChatListActivity>.headings(): List<String> {
        var found = emptyList<String>()
        onActivity { activity ->
            val list = activity.findViewById<ListView>(R.id.chats)
            found = (0 until list.childCount).map { list.getChildAt(it) }.filterIsInstance<TextView>().map { it.text.toString() }
        }
        return found
    }

    @Test
    fun aPinnedRowSitsUnderAPinnedHeadingAndTheOthersUnderChats() {
        fake.pin("messenger", "c2", true)
        useFake(fake)
        launch<ChatListActivity>().use { screen ->
            described("Messenger, pinned")
            eventually { assertEquals(listOf("Pinned", "Chats"), screen.headings()) }
        }
    }

    @Test
    fun aHeadingIsNotARowAndTakesNoClick() {
        fake.pin("messenger", "c2", true)
        useFake(fake)
        launch<ChatListActivity>().use { screen ->
            described("Messenger, pinned")
            screen.onActivity { activity ->
                val list = activity.findViewById<ListView>(R.id.chats)
                assertTrue(!list.adapter.isEnabled(0))
                assertTrue(list.adapter.isEnabled(1))
                assertEquals(true, (list.adapter.getView(0, null, list) as TextView).isAccessibilityHeading)
            }
        }
    }
}
