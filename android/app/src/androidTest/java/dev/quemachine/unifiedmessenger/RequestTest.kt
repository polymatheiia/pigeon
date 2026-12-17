package dev.quemachine.unifiedmessenger

import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

private val hidden = matches(withEffectiveVisibility(Visibility.GONE))
private val present = matches(withEffectiveVisibility(Visibility.VISIBLE))
private const val QUESTION = "Delete this request? It is deleted on Messenger too."

class RequestTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi()

    private fun openRequest(isGroup: Boolean = false): ActivityScenario<ThreadActivity> {
        fake.addChat("c1", "Stranger", unread = true, request = true, isGroup = isGroup)
        fake.add("c1", "m1", "do I know you?", 1000)
        useFake(fake)
        return ActivityScenario.launch(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Stranger"))
    }

    private fun tap(text: String) = onView(withText(text)).inRoot(isDialog()).perform(click())

    @Test
    fun openingSendsNoReceiptAndOffersNoReply() {
        openRequest().use {
            shows("do I know you?")
            eventually { onView(withId(R.id.request_box)).check(present) }
            onView(withId(R.id.send_box)).check(hidden)
            // Long enough for a receipt that was wrongly queued to arrive.
            SystemClock.sleep(300)
            assertEquals(emptyList<String>(), fake.markedRead)
        }
    }

    @Test
    fun acceptingBringsTheSendBox() {
        openRequest().use {
            eventually { onView(withId(R.id.accept)).check(present) }
            onView(withId(R.id.accept)).perform(click())
            eventually { onView(withId(R.id.send_box)).check(present) }
            onView(withId(R.id.request_box)).check(hidden)
            assertEquals(listOf("c1"), fake.accepted)
            eventually { assertEquals(listOf("c1"), fake.markedRead) }
        }
    }

    @Test
    fun deleteAsksFirst() {
        openRequest().use { screen ->
            eventually { onView(withId(R.id.delete_request)).check(present) }
            onView(withId(R.id.delete_request)).perform(click())
            onView(withText(QUESTION)).inRoot(isDialog()).check(matches(isDisplayed()))
            tap("Cancel")
            assertEquals(emptyList<String>(), fake.deleted)

            onView(withId(R.id.delete_request)).perform(click())
            tap("Delete")
            eventually { assertEquals(listOf("c1"), fake.deleted) }
            eventually { assertEquals(Lifecycle.State.DESTROYED, screen.state) }
        }
    }

    @Test
    fun deletingAGroupRequestSaysYouLeaveIt() {
        openRequest(isGroup = true).use {
            eventually { onView(withId(R.id.delete_request)).check(present) }
            onView(withId(R.id.delete_request)).perform(click())
            onView(withText("$QUESTION You will leave the group.")).inRoot(isDialog()).check(matches(isDisplayed()))
            tap("Cancel")
        }
    }

    @Test
    fun aThreadWhoseChatIsGoneClosesItself() {
        openRequest().use { screen ->
            shows("do I know you?")
            fake.remove("c1")
            eventually { assertEquals(Lifecycle.State.DESTROYED, screen.state) }
        }
    }
}
