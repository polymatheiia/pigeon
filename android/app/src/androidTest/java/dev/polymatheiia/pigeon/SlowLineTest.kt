package dev.polymatheiia.pigeon

import android.app.AlertDialog
import android.graphics.Bitmap
import android.graphics.Canvas
import android.text.TextUtils
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** A title or a name too long for its line scrolls slowly along it; with system animations off it stands still and is cut. */
class SlowLineTest {
    @get:Rule val permission = notifications()

    private val long = "Maximiliana Featherstonehaugh-Cholmondeley and the whole neighbourhood committee of the northern quarter"
    private val fake = FakeEngineApi().apply {
        addChat("c1", long)
        add("c1", "m1", "hello", 2000)
        addChat("c2", "Bob")
        add("c2", "m2", "hi", 1000)
    }

    @Before fun start() {
        AppSettings(context).clear()
        useFake(fake)
        animations("1.0")
    }

    @After fun stop() {
        AppSettings(context).clear()
        Engine.reset()
        animations("1.0")
    }

    private fun animations(scale: String) = putSetting("global", "animator_duration_scale", scale)

    private fun views(root: View): List<View> = listOf(root) + if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } else emptyList()
    private fun line(root: View, text: String) = views(root).filterIsInstance<TextView>().firstOrNull { it.text.toString() == text && it.width > 0 }

    /** What is seen of [view]: a view drawn alone leaves out how far it is scrolled, and centred text on one line is scrolled far. */
    private fun picture(view: View) = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { bitmap ->
        view.draw(Canvas(bitmap).apply { translate(-view.scrollX.toFloat(), -view.scrollY.toFloat()) })
    }

    /** Whether what [find] gives is drawn differently within a few seconds. */
    private fun <A : android.app.Activity> moves(screen: ActivityScenario<A>, find: (A) -> TextView?): Boolean {
        var first: Bitmap? = null
        val end = System.currentTimeMillis() + 4000
        while (System.currentTimeMillis() < end) {
            var moved = false
            screen.onActivity { activity ->
                val now = find(activity)?.let(::picture) ?: return@onActivity
                if (first == null) first = now else moved = !now.sameAs(first)
            }
            if (moved) return true
            Thread.sleep(200)
        }
        assertTrue("the text was never there", first != null)
        return false
    }

    private fun thread() = ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c1"), long))

    @Test
    fun aLongThreadTitleScrollsOnOneLine() {
        thread().use { screen ->
            assertTrue(moves(screen) { it.findViewById(R.id.title) })
            screen.onActivity {
                val title = it.findViewById<TextView>(R.id.title)
                assertEquals(1, title.lineCount)
                // What makes it run is not told to a screen reader as a state.
                val info = title.createAccessibilityNodeInfo()
                assertFalse("focused", info.isFocused)
                assertFalse("selected", info.isSelected)
            }
        }
    }

    @Test
    fun aLongNameInTheListScrollsAndAShortOneStands() {
        launch<ChatListActivity>().use { screen ->
            shows("Bob")
            assertTrue(moves(screen) { line(it.window.decorView, long) })
            assertFalse(moves(screen) { line(it.window.decorView, "Bob") })
        }
    }

    @Test
    fun aRowPaintedAgainWithTheSameNameDoesNotStartOver() {
        launch<ChatListActivity>().use { screen ->
            shows("Bob")
            screen.onActivity {
                val name = line(it.window.decorView, long)!!
                val layout = name.layout
                name.text = long
                assertSame(layout, name.layout)
            }
        }
    }

    private fun titled(check: (ActivityScenario<NewChatActivity>, () -> TextView) -> Unit) {
        ActivityScenario.launch(NewChatActivity::class.java).use { screen ->
            var dialog: AlertDialog? = null
            screen.onActivity { dialog = AlertDialog.Builder(it).setTitle(long).setItems(arrayOf("Pin"), null).showThemed() }
            eventually { screen.onActivity { assertTrue(line(dialog!!.window!!.decorView, long) != null) } }
            check(screen) { line(dialog!!.window!!.decorView, long)!! }
            screen.onActivity { dialog?.dismiss() }
        }
    }

    @Test
    fun aLongDialogTitleScrolls() = titled { screen, title ->
        assertTrue(moves(screen) { title() })
        screen.onActivity { assertEquals(1, title().lineCount) }
    }

    @Test
    fun withAnimationsOffEverythingStandsStillAndIsCutWithAnEllipsis() {
        animations("0")
        thread().use { screen ->
            assertFalse(moves(screen) { it.findViewById(R.id.title) })
            screen.onActivity {
                val title = it.findViewById<TextView>(R.id.title)
                assertEquals(TextUtils.TruncateAt.END, title.ellipsize)
                // Without the scrolling the second line is what lets more of it be read.
                assertEquals(2, title.maxLines)
            }
        }
        launch<ChatListActivity>().use { screen ->
            shows("Bob")
            assertFalse(moves(screen) { line(it.window.decorView, long) })
            screen.onActivity { assertTrue(line(it.window.decorView, long)!!.layout.getEllipsisCount(0) > 0) }
        }
        titled { screen, title ->
            screen.onActivity { assertEquals(TextUtils.TruncateAt.END, title().ellipsize) }
        }
    }
}
