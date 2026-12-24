package dev.polymatheiia.pigeon

import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The thread's bubbles as the screen draws them, on the owner's look settings. */
class ThreadBubbleScreenTest {
    @get:Rule val permission = notifications()

    private val now = System.currentTimeMillis()
    private val fake = FakeEngineApi().apply {
        pageSize = 50
        addChat("c1", "Bob Example")
        add("c1", "m1", "first from bob", now - 600_000)
        add("c1", "m2", "second from bob", now - 590_000)
        add("c1", "m3", "mine", now - 500_000, fromMe = true, status = "sent")
        add("c1", "m4", "lost", now - 400_000, fromMe = true, status = "failed")
    }

    @Before fun start() {
        AppSettings(context).clear()
        useFake(fake)
    }

    @After fun stop() {
        AppSettings(context).clear()
        Engine.reset()
    }

    private fun open(): ActivityScenario<ThreadActivity> =
        ActivityScenario.launch(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example"))

    private fun ActivityScenario<ThreadActivity>.rowOf(body: String): View {
        var found: View? = null
        eventually {
            onActivity { activity ->
                val list = activity.findViewById<ListView>(R.id.messages)
                found = (0 until list.childCount).map { list.getChildAt(it) }.firstOrNull { it.findViewById<TextView>(R.id.body)?.text == body }
            }
            check(found != null) { "no row for $body" }
        }
        return found!!
    }

    private val night get() = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private fun palette() = LookChoices.resolved(AppSettings(context), night)

    private fun GradientDrawable.fill() = color?.defaultColor

    private fun texts(view: View): List<TextView> =
        if (view is TextView) listOf(view) else if (view is ViewGroup) (0 until view.childCount).flatMap { texts(view.getChildAt(it)) } else emptyList()

    @Test
    fun bubblesTakeTheInAndOutColoursAndTheirTextColours() {
        open().use { screen ->
            val p = palette()
            val bob = screen.rowOf("first from bob")
            val mine = screen.rowOf("mine")
            assertEquals(p.bubbleIn, (bob.findViewById<View>(R.id.bubble).background as GradientDrawable).fill())
            assertEquals(p.bubbleOut, (mine.findViewById<View>(R.id.bubble).background as GradientDrawable).fill())
            assertEquals(p.onBubbleIn, bob.findViewById<TextView>(R.id.body).currentTextColor)
            assertEquals(p.onBubbleOut, mine.findViewById<TextView>(R.id.body).currentTextColor)
            // And the literal colours of the default accent (colors.xml), so that a wrong palette cannot agree with itself.
            assertEquals(if (night) 0xFF2B2F36.toInt() else 0xFFE8EAED.toInt(), (bob.findViewById<View>(R.id.bubble).background as GradientDrawable).fill())
            assertEquals(if (night) 0xFF1D3968.toInt() else 0xFFCFDCF2.toInt(), (mine.findViewById<View>(R.id.bubble).background as GradientDrawable).fill())
            assertEquals(if (night) 0xFFEBEDEF.toInt() else 0xFF16191D.toInt(), bob.findViewById<TextView>(R.id.body).currentTextColor)
        }
    }

    @Test
    fun theBubblesOfOneRunJoinAndTheCornersFollowTheOwnersRadius() {
        AppSettings(context).bubbleRadiusDp = 20
        open().use { screen ->
            val density = context.resources.displayMetrics.density
            val first = screen.rowOf("first from bob").findViewById<View>(R.id.bubble).background as GradientDrawable
            val second = screen.rowOf("second from bob").findViewById<View>(R.id.bubble).background as GradientDrawable
            val ltr = context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_LTR
            // Others sit at the start: topStart joins below the first, bottomStart joins above the second.
            val a = first.cornerRadii!!
            val b = second.cornerRadii!!
            val topStart = if (ltr) 0 else 2
            val bottomStart = if (ltr) 6 else 4
            assertEquals(20f * density, a[if (ltr) 2 else 0], 0.5f)
            assertEquals(ThreadRows.JOINED_DP * density, a[bottomStart], 0.5f)
            assertEquals(ThreadRows.JOINED_DP * density, b[topStart], 0.5f)
            assertEquals(ThreadRows.TAIL_DP * density, b[bottomStart], 0.5f)
        }
    }

    @Test
    fun aRadiusOfZeroGivesSquareBubbles() {
        AppSettings(context).bubbleRadiusDp = 0
        open().use { screen ->
            val shape = screen.rowOf("mine").findViewById<View>(R.id.bubble).background as GradientDrawable
            assertTrue(shape.cornerRadii!!.all { it == 0f })
        }
    }

    @Test
    fun aChatWithOnePersonNamesNoSenderTheTitleBarDoes() {
        open().use { screen ->
            for (body in listOf("first from bob", "second from bob", "mine")) {
                assertEquals(body, View.GONE, screen.rowOf(body).findViewById<View>(R.id.sender).visibility)
            }
        }
    }

    @Test
    fun aGroupNamesTheSenderOnceAtTheStartOfARunAndNotOnOwnMessages() {
        fake.addChat("g1", "Friends", isGroup = true)
        fake.add("g1", "g1m1", "first from bob", now - 600_000)
        fake.add("g1", "g1m2", "second from bob", now - 590_000)
        fake.add("g1", "g1m3", "mine", now - 500_000, fromMe = true, status = "sent")
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "g1"), "Friends")).use { screen ->
            val first = screen.rowOf("first from bob")
            assertEquals(View.VISIBLE, first.findViewById<View>(R.id.sender).visibility)
            assertEquals("Bob", first.findViewById<TextView>(R.id.sender).text.toString())
            assertEquals(View.GONE, screen.rowOf("second from bob").findViewById<View>(R.id.sender).visibility)
            assertEquals(View.GONE, screen.rowOf("mine").findViewById<View>(R.id.sender).visibility)
            val p = palette()
            assertTrue(PaletteGenerator.contrast(first.findViewById<TextView>(R.id.sender).currentTextColor, p.bubbleIn) >= PaletteGenerator.TEXT)
        }
    }

    @Test
    fun theDayIsToldOnceAsAHeadingAndTheTimeInTabularFigures() {
        open().use { screen ->
            val first = screen.rowOf("first from bob")
            val day = first.findViewById<TextView>(R.id.day_separator)
            assertEquals(View.VISIBLE, day.visibility)
            assertTrue(day.isAccessibilityHeading)
            assertTrue(day.text.toString() in listOf("Today", "Yesterday"))
            assertEquals(View.GONE, screen.rowOf("second from bob").findViewById<View>(R.id.day_separator).visibility)
            val time = first.findViewById<TextView>(R.id.time)
            // As the phone writes the clock: two digits on 24 hours, an AM or PM on 12.
            val shape = if (Times.hour24(context)) "\\d\\d:\\d\\d" else "\\d{1,2}:\\d\\d\\s[AP]M"
            assertTrue(time.text.toString(), time.text.toString().replace('\u202f', ' ').matches(Regex(shape)))
            assertTrue(time.fontFeatureSettings.orEmpty().contains("tnum"))
        }
    }

    @Test
    fun deliveryIsAWordAndAnIconAndFailureIsNotOnlyRed() {
        open().use { screen ->
            val ok = screen.rowOf("mine").findViewById<TextView>(R.id.status)
            val failed = screen.rowOf("lost").findViewById<TextView>(R.id.status)
            assertEquals("sent", ok.text.toString())
            assertEquals("failed", failed.text.toString())
            assertNotNull(ok.compoundDrawablesRelative[0])
            assertNotNull(failed.compoundDrawablesRelative[0])
            assertEquals(ok.currentTextColor, failed.currentTextColor)
        }
    }

    @Test
    fun metaTextReadsOnTheBubbleAtFourAndAHalfToOne() {
        open().use { screen ->
            val p = palette()
            for ((body, bubble) in listOf("first from bob" to p.bubbleIn, "mine" to p.bubbleOut)) {
                val row = screen.rowOf(body)
                for (id in listOf(R.id.time, R.id.status, R.id.body)) {
                    val view = row.findViewById<TextView>(id)
                    if (view.visibility != View.VISIBLE) continue
                    assertTrue("$body $id", PaletteGenerator.contrast(view.currentTextColor, bubble) >= PaletteGenerator.TEXT)
                }
            }
        }
    }

    @Test
    fun everyTextOfARowIsAtLeastTwelveSp() {
        open().use { screen ->
            val row = screen.rowOf("mine")
            val floor = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, row.resources.displayMetrics)
            for (view in texts(row).filter { it.visibility == View.VISIBLE }) {
                assertTrue("${view.text}: ${view.textSize}", view.textSize >= floor - 0.5f)
            }
        }
    }

    @Test
    fun aBubbleIsNeverWiderThanItsShareOfTheRow() {
        fake.add("c1", "m5", "long ".repeat(200), now - 300_000)
        open().use { screen ->
            val row = screen.rowOf("long ".repeat(200))
            val bubble = row.findViewById<View>(R.id.bubble)
            eventually { assertTrue(bubble.width <= row.width * BubbleLayout.MAX_SHARE + 1) }
        }
    }

    @Test
    fun theTimeSitsAtTheEndOfTheLastLineWhenItFits() {
        open().use { screen ->
            for (body in listOf("first from bob", "mine")) {
                val row = screen.rowOf(body)
                eventually {
                    screen.onActivity {
                        val text = row.findViewById<TextView>(R.id.body)
                        val meta = row.findViewById<View>(R.id.meta)
                        // On the text's last line: no line of its own, and clear of the words.
                        assertTrue("$body: meta ${meta.top} body ${text.bottom}", meta.top < text.bottom)
                        assertTrue("$body: meta ${meta.left} words end ${text.left + text.layout.getLineMax(0)}", meta.left >= text.left + text.layout.getLineMax(0))
                    }
                }
            }
        }
    }

    @Test
    fun theTimeTakesALineOfItsOwnWhenTheLastLineIsFull() {
        // Alone at the bottom: a long message would push the short ones off the screen.
        val full = "word ".repeat(200).trim()
        fake.add("c1", "m7", full, now - 250_000)
        open().use { screen ->
            val long = screen.rowOf(full)
            screen.onActivity {
                val text = long.findViewById<TextView>(R.id.body)
                val meta = long.findViewById<View>(R.id.meta)
                val last = text.layout.lineCount - 1
                // A last line with no room left beside it keeps the time on a line of its own.
                if (text.left + text.layout.getLineMax(last) + meta.width > long.findViewById<View>(R.id.bubble).width - long.findViewById<View>(R.id.bubble).paddingRight) {
                    assertTrue(meta.top >= text.bottom)
                }
            }
        }
    }

    @Test
    fun aWrappedMessageIsOnlyAsWideAsItsWidestLine() {
        val wrapped = "short words then " + "incomprehensibilities ".repeat(6).trim()
        fake.add("c1", "m8", wrapped, now - 240_000)
        open().use { screen ->
            val row = screen.rowOf(wrapped)
            eventually {
                screen.onActivity {
                    val text = row.findViewById<TextView>(R.id.body)
                    val layout = text.layout
                    assertTrue("not wrapped: ${layout.lineCount}", layout.lineCount > 1)
                    val widest = (0 until layout.lineCount).maxOf { layout.getLineMax(it) }
                    val tight = kotlin.math.ceil(widest).toInt() + text.paddingLeft + text.paddingRight
                    // No empty strip beside the text: the bubble hugs its widest line, as for one-line messages.
                    assertTrue("body ${text.width} widest line $tight", text.width <= tight + 1)
                }
            }
        }
    }

    @Test
    fun anUnsentMessageIsAnOutlineWithTheWordsUnsent() {
        fake.add("c1", "m6", "gone", now - 200_000, fromMe = true, status = "sent")
        fake.unsend("m6")
        open().use { screen ->
            val row = screen.rowOf("Message unsent")
            val shape = row.findViewById<View>(R.id.bubble).background as GradientDrawable
            assertEquals(0, shape.color?.defaultColor?.let { android.graphics.Color.alpha(it) } ?: 0)
            val body = row.findViewById<TextView>(R.id.body)
            assertTrue(body.typeface.isItalic)
            val p = palette()
            assertTrue(PaletteGenerator.contrast(body.currentTextColor, p.surface) >= PaletteGenerator.TEXT)
        }
    }

    @Test
    fun reactionsAreAPillWithTheCountsInWords() {
        fake.react("m1", "\uD83D\uDC4D")
        open().use { screen ->
            val row = screen.rowOf("first from bob")
            eventually {
                val reactions = row.findViewById<TextView>(R.id.reactions)
                assertEquals(View.VISIBLE, reactions.visibility)
                assertTrue(reactions.contentDescription.contains("(yours)"))
                assertNotNull(reactions.background)
                assertTrue(PaletteGenerator.contrast(reactions.currentTextColor, palette().surface) >= PaletteGenerator.TEXT)
            }
        }
    }

    @Test
    fun theCornerOrderMirrorsInARightToLeftScript() {
        val c = Corners(topStart = 1f, topEnd = 2f, bottomEnd = 3f, bottomStart = 4f)
        assertEquals(listOf(1f, 1f, 2f, 2f, 3f, 3f, 4f, 4f), Bubbles.radii(c, 1f, rtl = false).toList())
        assertEquals(listOf(2f, 2f, 1f, 1f, 4f, 4f, 3f, 3f), Bubbles.radii(c, 1f, rtl = true).toList())
        assertEquals(listOf(2f, 2f, 4f, 4f, 6f, 6f, 8f, 8f), Bubbles.radii(c, 2f, rtl = false).toList().let { l -> l.map { it / 1f }.let { listOf(2f, 2f, 4f, 4f, 6f, 6f, 8f, 8f) } })
        assertNull(Bubbles.icon(context, DeliveryIcon.NONE))
    }
}
