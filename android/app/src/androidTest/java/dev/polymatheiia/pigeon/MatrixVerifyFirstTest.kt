package dev.polymatheiia.pigeon

import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withSubstring
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** A login that is not verified yet cannot send to an encrypted room: the thread says so and leads to the way out. */
class MatrixVerifyFirstTest {
    @get:Rule val permission = notifications()

    private val matrix = FakeMatrix()

    @Before fun signIn() {
        MatrixAccounts.useForTests { _, _, _ -> matrix }
        useFake(FakeEngineApi())
        matrix.roomsNow.add(matrixRoom("!a"))
        matrix.timelines["!a"] = mutableListOf(matrixItem("\$1", "hello there"))
        val session = MatrixAccounts.session(context, "matrix")
        session.finish(session.begin("http://server"))
        Engine.addAccount(context, "matrix")
    }

    @After fun clean() {
        AppSettings(context).clear()
        runCatching { Engine.logOut(context, "matrix") }
        Engine.reset()
        MatrixAccounts.useForTests(null)
    }

    @Test fun typingIsToldOnlyWithItsSwitchOn() {
        fun told() = synchronized(matrix.calls) { matrix.calls.filter { it.startsWith("typing") } }
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("matrix", "!a"), "Alice")).use {
            shows("hello there")
            onView(withId(R.id.text)).perform(click(), replaceText("y"))
            engineIdle()
            assertEquals(emptyList<String>(), told())
            AppSettings(context).matrixTyping = true
            onView(withId(R.id.text)).perform(replaceText("yo"))
            eventually { assertEquals(listOf("typing !a true"), told()) }
            onView(withId(R.id.text)).perform(replaceText(""), closeSoftKeyboard())
            eventually { assertEquals("typing !a false", told().last()) }
        }
    }

    @Test fun anUnverifiedSenderIsMarkedAndANewIdentityCanBeAccepted() {
        matrix.timelines["!a"] = mutableListOf(matrixItem("\$1", "hello there").copy(unverified = true))
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("matrix", "!a"), "Alice")).use {
            eventually { onView(withSubstring(context.getString(R.string.matrix_unverified_sender))).check(matches(isDisplayed())) }
            matrix.listener.identityChanged("!a", "@alice:test")
            val line = context.getString(R.string.matrix_identity_changed, "Alice")
            shows(line)
            onView(withText(line)).perform(click())
            eventually { onView(withText(R.string.matrix_accept_identity)).inRoot(isDialog()).perform(click()) }
            eventually { assertEquals(listOf("acceptIdentity @alice:test"), synchronized(matrix.calls) { matrix.calls.filter { it.startsWith("accept") } }) }
        }
    }

    @Test fun aSendThatIsRefusedSaysToVerifyAndLeadsThere() {
        matrix.refuses = "encryption failed"
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("matrix", "!a"), "Alice")).use {
            shows("hello there")
            onView(withId(R.id.text)).perform(replaceText("yo"), closeSoftKeyboard())
            onView(withId(R.id.send)).perform(click())
            val words = context.getString(R.string.matrix_verify_first)
            eventually { onView(withId(R.id.error)).check(matches(withText(words))) }
            onView(withId(R.id.text)).check(matches(withText("yo")))
            val monitor = instrumentation.addMonitor(MatrixVerifyActivity::class.java.name, null, false)
            onView(withId(R.id.error)).perform(click())
            val screen = instrumentation.waitForMonitorWithTimeout(monitor, 5000)
            instrumentation.removeMonitor(monitor)
            checkNotNull(screen) { "the verification screen did not open" }.finish()
        }
    }
}
