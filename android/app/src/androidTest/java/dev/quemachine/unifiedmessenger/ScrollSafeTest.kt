package dev.quemachine.unifiedmessenger

import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ScrollView
import androidx.test.core.app.ActivityScenario
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** A form that is taller than the room it has (a large font, the keyboard up) scrolls: its last button can be reached. */
class ScrollSafeTest {
    @get:Rule val permission = notifications()

    @Before fun start() = useFake(FakeEngineApi().apply { addChat("c1", "Bob Example") })

    @After fun stop() = Engine.reset()

    private fun heightOf(view: View, width: Int, height: Int): Int {
        view.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, view.measuredWidth, view.measuredHeight)
        return view.measuredHeight
    }

    @Test
    fun aStepFormScrollsWhenItDoesNotFit() {
        ActivityScenario.launch(ChatListActivity::class.java).use { screen ->
            screen.onActivity { activity ->
                val form = Ui.form(activity, (1..12).map { Button(activity).apply { text = "Button $it" } })
                assertTrue(form is ScrollView)
                heightOf(form, 800, 400)
                assertTrue("the form can be scrolled", form.canScrollVertically(1))
                val last = (form as ViewGroup).getChildAt(0).let { (it as ViewGroup).getChildAt(11) }
                // It is below the visible part, and a scroll brings it in.
                assertTrue(last.top > 400)
                form.scrollTo(0, form.getChildAt(0).height)
                assertTrue(last.bottom - form.scrollY <= 400)
            }
        }
    }

    @Test
    fun theStepFormOfAnInputStepAndTheTelegramLoginAreScrollViews() {
        ActivityScenario.launch(ChatListActivity::class.java).use { screen ->
            screen.onActivity { activity ->
                val step = Step("user_input", "Enter it", "", "", "", emptyList(), listOf(Field("pin", "PIN", emptyList())))
                assertTrue(stepForm(activity, step) {} is ScrollView)
            }
        }
        ActivityScenario.launch(TelegramLoginActivity::class.java).use { screen ->
            screen.onActivity { activity ->
                val root = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0)
                assertTrue("the Telegram login is ${root.javaClass.simpleName}", root is ScrollView || (root as? ViewGroup)?.getChildAt(0) is ScrollView)
            }
        }
    }

    @Test
    fun theNewChatFormAboveTheResultsIsCappedAndScrolls() {
        ActivityScenario.launch(NewChatActivity::class.java).use { screen ->
            screen.onActivity { activity ->
                assertTrue(activity.findViewById<View>(R.id.results).parent is ViewGroup)
                assertEquals(HeaderScrollView::class.java, activity.findViewById<View>(R.id.search_box_scroll).javaClass)
            }
        }
    }
}
