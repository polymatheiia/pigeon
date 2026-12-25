package dev.polymatheiia.pigeon

import android.view.View
import android.widget.ListView
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Motion only where it explains a change, and none when the system's animations are off. */
class ThreadMotionTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "hello there", 1000)
    }
    private val resolver get() = context.contentResolver
    private var scaleBefore = 1f

    private fun scale(value: String) {
        putSetting("global", "animator_duration_scale", value)
    }

    @Before fun start() {
        scaleBefore = android.provider.Settings.Global.getFloat(resolver, android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        useFake(fake)
    }

    @After fun stop() {
        putSetting("global", "animator_duration_scale", scaleBefore.toString())
        Engine.reset()
    }

    private fun open(): ActivityScenario<ThreadActivity> =
        ActivityScenario.launch(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example"))

    private fun rowOf(screen: ActivityScenario<ThreadActivity>, body: String): View {
        var found: View? = null
        eventually {
            screen.onActivity { a ->
                val list = a.findViewById<ListView>(R.id.messages)
                found = (0 until list.childCount).map { list.getChildAt(it) }.firstOrNull { it.findViewById<TextView>(R.id.body)?.text == body }
            }
            check(found != null)
        }
        return found!!
    }

    private fun onMain(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(block)

    /** That a new message moves in is the unit test below; this one is only about the rows a thread opens with. */
    @Test
    fun theRowsAThreadOpensWithAreAtRest() {
        scale("1")
        open().use { screen ->
            val first = rowOf(screen, "hello there")
            assertEquals(1f, first.alpha, 0f)
            assertEquals(0f, first.translationY, 0f)
        }
    }

    @Test
    fun arrivingStartsHiddenAndLowerAndEndsAtRest() {
        scale("1")
        val view = View(context)
        onMain { ThreadMotion.arrive(view, reduced = false) }
        assertEquals(0f, view.alpha, 0f)
        assertTrue(view.translationY > 0f)
        eventually { assertEquals(1f, view.alpha, 0f); assertEquals(0f, view.translationY, 0f) }
    }

    @Test
    fun withAnimationsOffANewRowGetsAShortFadeAndNeverMoves() {
        scale("1")
        val view = View(context)
        onMain { ThreadMotion.arrive(view, reduced = true) }
        assertEquals(0.6f, view.alpha, 0.001f)
        assertEquals(0f, view.translationY, 0f)
        eventually { assertEquals(1f, view.alpha, 0f) }
        onMain { ThreadMotion.chipChanged(view, reduced = true) }
        assertEquals(1f, view.alpha, 0f)
    }

    @Test
    fun bothMovementsShareOnePathInterpolator() {
        scale("1")
        assertTrue(ThreadMotion.CURVE is android.view.animation.PathInterpolator)
        val arriving = View(context)
        val chip = View(context)
        onMain { ThreadMotion.arrive(arriving, reduced = false); ThreadMotion.chipChanged(chip, reduced = false) }
        assertTrue(arriving.animate().interpolator === ThreadMotion.CURVE)
        assertTrue(chip.animate().interpolator === ThreadMotion.CURVE)
    }

    @Test
    fun theOwnersOwnMessageFadesButDoesNotRise() {
        scale("1")
        val mine = View(context)
        onMain { ThreadMotion.arrive(mine, reduced = false, rise = false) }
        assertEquals(0f, mine.alpha, 0f)
        assertEquals(0f, mine.translationY, 0f)
    }

    /** A refresh binds the same row again while it moves in: the arrival must go on, not be reset to rest. */
    @Test
    fun aRefreshThatRebindsTheRowDoesNotCutTheArrivalShort() {
        scale("1")
        val screen = open()
        screen.use {
            rowOf(it, "hello there")
            it.onActivity { a ->
                val list = a.findViewById<ListView>(R.id.messages)
                val adapter = MessageAdapter(a, a.media, {}, {}, {})
                val message = Message("mx", "Bob", "newcomer", "", 5000, false)
                adapter.add(message)
                adapter.fresh = setOf(message.inThread)
                val row = adapter.getView(0, null, list)
                assertEquals(0f, row.alpha, 0f)
                // The refresh: the same message, the same row, no longer "fresh".
                adapter.getView(0, row, list)
                assertEquals("arrival was reset by the rebind", 0f, row.alpha, 0f)
                assertTrue(row.translationY > 0f)
                // Another message in the same row is a different matter.
                adapter.add(Message("my", "Bob", "other", "", 6000, false))
                adapter.getView(1, row, list)
                assertEquals(1f, row.alpha, 0f)
            }
        }
    }

    @Test
    fun withTheSystemAnimationScaleAtZeroTheScreenSaysReducedAndANewMessageIsAtRestAtOnce() {
        scale("0")
        assertTrue(Motion.reduced(context))
        open().use { screen ->
            rowOf(screen, "hello there")
            fake.deliver("c1", "m2", "still there?", 2000)
            val arrived = rowOf(screen, "still there?")
            var rise = -1f
            onMain { rise = arrived.translationY }
            eventually { var a = -1f; onMain { a = arrived.alpha }; assertEquals(1f, a, 0f) }
            assertEquals(0f, rise, 0f)
        }
    }

    @Test
    fun theScaleAtOneIsNotReduced() {
        scale("1")
        assertFalse(Motion.reduced(context))
    }

    @Test
    fun aRecycledRowForgetsTheMovementOfItsLastMessage() {
        val view = View(context)
        onMain { ThreadMotion.arrive(view, reduced = false); ThreadMotion.rest(view) }
        assertEquals(1f, view.alpha, 0f)
        assertEquals(0f, view.translationY, 0f)
    }

    @Test
    fun aScrollToAQuotedMessageJumpsWhenTheOwnerTurnedAnimationsOff() {
        val before = shell("settings get global animator_duration_scale").trim().toFloatOrNull() ?: 1f
        try {
            putSetting("global", "animator_duration_scale", "0")
            val list = android.widget.ListView(context)
            list.adapter = android.widget.ArrayAdapter(context, android.R.layout.simple_list_item_1, List(40) { "row $it" })
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                val exactly = { n: Int -> View.MeasureSpec.makeMeasureSpec(n, View.MeasureSpec.EXACTLY) }
                list.measure(exactly(400), exactly(400))
                list.layout(0, 0, 400, 400)
                Motion.scrollTo(list, 30)
                list.measure(exactly(400), exactly(400))
                list.layout(0, 0, 400, 400)
                // A jump has moved by the next layout; a smooth scroll starts on the next frame.
                assertTrue("first visible ${list.firstVisiblePosition}", list.firstVisiblePosition >= 25)
            }
        } finally {
            putSetting("global", "animator_duration_scale", before.toString())
        }
    }
}
