package dev.quemachine.unifiedmessenger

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
    fun withAnimationsOffNothingStartsHiddenOrMoves() {
        val view = View(context)
        onMain { ThreadMotion.arrive(view, reduced = true) }
        assertEquals(1f, view.alpha, 0f)
        assertEquals(0f, view.translationY, 0f)
        onMain { ThreadMotion.chipChanged(view, reduced = true) }
        assertEquals(1f, view.alpha, 0f)
    }

    @Test
    fun withTheSystemAnimationScaleAtZeroTheScreenSaysReducedAndANewMessageIsAtRestAtOnce() {
        scale("0")
        assertTrue(Motion.reduced(context))
        open().use { screen ->
            rowOf(screen, "hello there")
            fake.deliver("c1", "m2", "still there?", 2000)
            val arrived = rowOf(screen, "still there?")
            var alpha = -1f
            var rise = -1f
            onMain { alpha = arrived.alpha; rise = arrived.translationY }
            assertEquals(1f, alpha, 0f)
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
