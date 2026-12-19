package dev.quemachine.unifiedmessenger

import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.ViewAssertion
import androidx.test.espresso.action.ViewActions.longClick
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The reaction picker of the long-press menu is built in code: it follows the dp and sp tokens. */
class ThreadPickerTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        addChat("c1", "Bob Example")
        add("c1", "m1", "see you at six?", 1000)
        allow("m1", react = true, reply = true)
    }

    private fun open(): ActivityScenario<ThreadActivity> {
        useFake(fake)
        return ActivityScenario.launch(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example"))
    }

    private fun cells(root: View): List<TextView> =
        if (root is ViewGroup) (0 until root.childCount).flatMap { cells(root.getChildAt(it)) }
        else if (root is TextView && root.tag == "react") listOf(root) else emptyList()

    @Test
    fun everyEmojiIsAFingerWideAndHighAndSizedByTheTypeScale() {
        open().use {
            shows("see you at six?")
            onView(withText("see you at six?")).perform(longClick())
            eventually {
                onView(withContentDescription("React \uD83D\uDC4D")).inRoot(isDialog()).check(ViewAssertion { view, error ->
                    if (view == null) throw error!!
                    val all = cells(view.rootView)
                    assertEquals(MessageActions.QUICK.size, all.size)
                    val touch = view.resources.getDimension(R.dimen.touch_min)
                    val size = view.resources.getDimension(R.dimen.text_emoji)
                    for (cell in all) {
                        assertTrue("${cell.width}x${cell.height}", cell.width >= touch - 1 && cell.height >= touch - 1)
                        assertEquals(size, cell.textSize, 0.5f)
                        assertTrue(cell.isFocusable)
                    }
                })
            }
        }
    }

    @Test
    fun atTwoHundredPercentTextTheEmojiWrapInsteadOfLeavingTheScreen() {
        val shell = { cmd: String -> InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd).close() }
        val before = android.provider.Settings.System.getFloat(context.contentResolver, android.provider.Settings.System.FONT_SCALE, 1f)
        try {
            shell("settings put system font_scale 2.0")
            open().use {
                shows("see you at six?")
                onView(withText("see you at six?")).perform(longClick())
                eventually {
                    onView(withContentDescription("React \uD83D\uDC4D")).inRoot(isDialog()).check(ViewAssertion { view, error ->
                        if (view == null) throw error!!
                        val screen = view.resources.displayMetrics.widthPixels
                        for (cell in cells(view.rootView)) {
                            val at = IntArray(2).also { cell.getLocationOnScreen(it) }
                            assertTrue("cell at ${at[0]}+${cell.width} of $screen", at[0] >= 0 && at[0] + cell.width <= screen)
                        }
                    })
                }
            }
        } finally {
            shell("settings put system font_scale $before")
        }
    }
}
