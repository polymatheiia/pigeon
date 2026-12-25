package dev.polymatheiia.pigeon

import android.view.WindowManager
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** The screen that links Signal by a QR code, against a fake engine: nothing reaches Signal. */
class SignalLoginScreenTest {
    @get:Rule val permission = notifications()

    private val messenger = FakeEngineApi()
    private val signal = FakeEngineApi().apply { isLoggedIn = false }

    /** What each wait returns, when the test says; a wait without one blocks, as the engine's does. */
    private val answers = LinkedBlockingQueue<() -> String>()

    @Before
    fun setUp() {
        useSignal(messenger, signal)
        signal.whileWaiting = {
            val next = answers.poll(20, TimeUnit.SECONDS) ?: error("the wait was never ended")
            synchronized(signal.loginSteps) { signal.loginSteps.addFirst(next) }
        }
        // As the engine does: a cancel ends the wait that runs.
        signal.whenCancelled = { answers.put { error("the login was cancelled") } }
    }

    @After
    fun tearDown() {
        answers.put { error("the test is over") }
        Engine.reset()
        TestHooks.resetAll()
        wipeAccounts(NetworkKind.SIGNAL)
    }

    private fun open() = ActivityScenario.launch(SignalLoginActivity::class.java)

    private fun text(id: Int, vararg args: Any) = context.getString(id, *args)

    private fun tap(label: String) = eventually { onView(withText(label)).perform(scrollTo(), click()) }

    private fun show() {
        signal.loginSteps.add(signalStep("display_and_wait", "sgnl://one"))
        tap(text(R.string.signal_show_code))
    }

    private fun drawn(vararg texts: String) = eventually { assertEquals(texts.toList(), SignalFakes.drawn.toList()) }

    private fun awake(scenario: ActivityScenario<SignalLoginActivity>): Boolean {
        var on = false
        scenario.onActivity { on = it.window.attributes.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0 }
        return on
    }

    @Test
    fun itSaysWhatIsNeededAndTheRiskAndAsksNothingBeforeTheTap() {
        open().use {
            shows(text(R.string.signal_second_screen))
            shows(text(R.string.signal_risk))
            engineIdle()
            assertEquals(0, signal.loginsStarted)
        }
    }

    @Test
    fun theCodeIsWaitedForAtOnceAndANewOneReplacesIt() {
        open().use { scenario ->
            show()
            eventually { assertEquals(1, signal.loginWaits) }
            drawn("sgnl://one")
            assertEquals("qr", signal.loginFlow)
            assertTrue(awake(scenario))
            answers.put(signalStep("display_and_wait", "sgnl://two"))
            eventually { assertEquals(2, signal.loginWaits) }
            drawn("sgnl://one", "sgnl://two")
            scenario.onActivity { assertEquals(1, count(it.findViewById(android.R.id.content), R.id.signal_qr)) }
        }
    }

    /** The other phone's camera has to see the whole code. */
    @Test
    fun theCodeFitsAPhoneOnItsSide() {
        open().use { scenario ->
            show()
            drawn("sgnl://one")
            scenario.onActivity { it.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE }
            eventually {
                scenario.onActivity {
                    val screen = it.window.decorView
                    val code = it.findViewById<android.view.View>(R.id.signal_qr)
                    assertTrue("on its side", screen.width > screen.height)
                    assertTrue("${code.height} of ${screen.height}", code.height in 1..screen.height * 7 / 10)
                }
            }
        }
    }

    private fun count(view: android.view.View, id: Int): Int = (if (view.id == id) 1 else 0) +
        ((view as? android.view.ViewGroup)?.let { g -> (0 until g.childCount).sumOf { count(g.getChildAt(it), id) } } ?: 0)

    @Test
    fun completeClosesTheScreen() {
        open().use { scenario ->
            show()
            eventually { assertEquals(1, signal.loginWaits) }
            signal.isLoggedIn = true
            answers.put(signalStep("complete"))
            eventually { assertEquals(androidx.lifecycle.Lifecycle.State.DESTROYED, scenario.state) }
        }
        assertEquals(0, signal.loginCancels)
    }

    @Test
    fun leavingCancels() {
        open().use {
            show()
            eventually { assertEquals(1, signal.loginWaits) }
        }
        eventually { assertEquals(1, signal.loginCancels) }
    }

    @Test
    fun aRebuiltScreenKeepsTheCodeAndTheWait() {
        open().use { scenario ->
            show()
            eventually { assertEquals(1, signal.loginWaits) }
            scenario.recreate()
            eventually { onView(withId(R.id.signal_qr)).perform(scrollTo()) }
            engineIdle()
            assertEquals(1, signal.loginsStarted)
            assertEquals(1, signal.loginWaits)
            assertEquals(0, signal.loginCancels)
            assertTrue(awake(scenario))
        }
    }

    private fun failsWith(engine: String, words: String) {
        open().use { scenario ->
            show()
            eventually { assertEquals(1, signal.loginWaits) }
            answers.put { error(engine) }
            shows(words)
            assertTrue(!awake(scenario))
            // And one tap tries again, from the start.
            tap(text(R.string.thread_try_again))
            shows(text(R.string.signal_second_screen))
        }
    }

    @Test
    fun thePairingLimitSaysWhenToTryAgain() {
        open().use {
            signal.loginSteps.add { error("too many pairing attempts: try again later after 15:42") }
            tap(text(R.string.signal_show_code))
            shows(text(R.string.signal_error_limit, "15:42"))
        }
    }

    @Test
    fun anotherAccountIsSaid() =
        failsWith("this is another account: log in with the one you used here before", text(R.string.signal_error_other_account))

    @Test
    fun aCodeNobodyScannedIsSaid() =
        failsWith("The QR code wasn't scanned in time, please start a new login", text(R.string.signal_error_timeout))

    @Test
    fun aFullDeviceListIsSaid() = failsWith(
        "Your Signal account already has the maximum number of linked devices. Remove one in the Signal app and try again",
        text(R.string.signal_error_device_limit),
    )

    @Test
    fun aSlowdownIsSaid() = failsWith(
        "Signal rate-limited the linking attempt, please wait a few minutes and try again",
        text(R.string.signal_error_rate_limited),
    )

    @Test
    fun aBusyEngineIsSaid() = failsWith("the previous login step is still running", text(R.string.signal_error_busy))

    @Test
    fun noConnectionIsSaid() = failsWith(
        "failed to connect: failed to WebSocket dial: dial tcp: lookup chat.signal.org: no such host",
        text(R.string.signal_error_offline),
    )

    @Test
    fun anUnlinkedAccountIsLinkedAgain() {
        signal.haltedCode = "signal-logged-out"
        signal.isLoggedIn = true
        open().use {
            show()
            eventually { assertEquals(listOf(CHECKED_ACCOUNT), signal.loginConfirmations.toList()) }
            drawn("sgnl://one")
        }
    }
}
