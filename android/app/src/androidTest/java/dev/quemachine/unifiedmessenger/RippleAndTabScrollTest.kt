package dev.quemachine.unifiedmessenger

import android.graphics.drawable.RippleDrawable
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.ViewAssertion
import androidx.test.espresso.action.ViewActions.longClick
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Every touch target has a ripple (and so a visible focus), and the folder tabs scroll only when the selection moves. */
class RippleAndTabScrollTest {
    @get:Rule val permission = notifications()

    private fun onMain(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(block)

    private fun palette() = LookChoices.resolved(AppSettings(context), false)

    private fun tabs() = FolderTabs.model(List(12) { Folder(it + 1L, "Folder number $it", "", it, FolderRules(), 0, 0, 0) }, 0, 0)

    /** A bar of twelve tabs 300 px wide in a real window (its scroll is posted, so it must be attached). */
    private fun withBar(block: (FolderTabBar) -> Unit) {
        useFake(FakeEngineApi().apply { addChat("c1", "Bob Example") })
        ActivityScenario.launch(ChatListActivity::class.java).use { screen ->
            lateinit var bar: FolderTabBar
            screen.onActivity { a ->
                bar = FolderTabBar(a)
                a.addContentView(bar, ViewGroup.LayoutParams(300, 150))
                bar.show(tabs(), 0, palette()) {}
            }
            eventually { assertTrue(bar.width == 300 && bar.getChildAt(0).width > 600) }
            block(bar)
        }
    }

    private fun settle() = InstrumentationRegistry.getInstrumentation().waitForIdleSync()

    @Test
    fun theTabsScrollToTheChosenTabWhenItChanges() = withBar { bar ->
        onMain { bar.show(tabs(), 12, palette()) {} }
        eventually { assertTrue("scrollX ${bar.scrollX}", bar.scrollX > 0) }
    }

    @Test
    fun aRebuildWithTheSameSelectionLeavesTheScrollAlone() = withBar { bar ->
        onMain { bar.show(tabs(), 12, palette()) {} }
        eventually { assertTrue(bar.scrollX > 0) }
        // The owner scrolled back by hand; a refresh rebuilds the tabs with the same selection.
        onMain { bar.scrollTo(0, 0); bar.show(tabs(), 12, palette()) {} }
        settle()
        Thread.sleep(500)
        assertEquals(0, bar.scrollX)
    }

    @Test
    fun aFingerOnTheBarKeepsItFromMoving() = withBar { bar ->
        onMain { bar.dispatchTouchEvent(MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 5f, 5f, 0)) }
        onMain { bar.show(tabs(), 12, palette()) {} }
        settle()
        Thread.sleep(500)
        assertEquals(0, bar.scrollX)
        onMain { bar.dispatchTouchEvent(MotionEvent.obtain(0, 10, MotionEvent.ACTION_CANCEL, 5f, 5f, 0)) }
    }

    @Test
    fun everyTabHasARipple() = withBar { bar ->
        val row = bar.getChildAt(0) as ViewGroup
        for (i in 0 until row.childCount) assertTrue("tab $i", row.getChildAt(i).background is RippleDrawable)
    }

    @Test
    fun theFilterChipsHaveARipple() {
        useFake(FakeEngineApi().apply { addChat("c1", "Bob Example") })
        ActivityScenario.launch(ChatListActivity::class.java).use { screen ->
            screen.onActivity { a ->
                for (id in listOf(R.id.filter_all, R.id.filter_unread, R.id.filter_snoozed, R.id.filter_scheduled)) {
                    assertTrue("chip $id", a.findViewById<View>(id).background is RippleDrawable)
                }
            }
        }
    }

    @Test
    fun theReactionCellsHaveARipple() {
        val fake = FakeEngineApi().apply {
            addChat("c1", "Bob Example")
            add("c1", "m1", "see you at six?", 1000)
            allow("m1", react = true, reply = true)
        }
        useFake(fake)
        fun cells(root: View): List<TextView> =
            if (root is ViewGroup) (0 until root.childCount).flatMap { cells(root.getChildAt(it)) }
            else if (root is TextView && root.tag == "react") listOf(root) else emptyList()
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example")).use {
            shows("see you at six?")
            onView(withText("see you at six?")).perform(longClick())
            eventually {
                onView(withContentDescription("React \uD83D\uDC4D")).inRoot(isDialog()).check(ViewAssertion { view, error ->
                    if (view == null) throw error!!
                    val all = cells(view.rootView)
                    assertTrue(all.isNotEmpty())
                    for (cell in all) assertTrue(cell.background is RippleDrawable)
                })
            }
        }
    }
}
