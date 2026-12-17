package dev.quemachine.unifiedmessenger

import android.os.Process
import android.os.SystemClock
import android.view.WindowManager
import android.webkit.CookieManager
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.lifecycle.Lifecycle
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isEnabled
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException

/**
 * The login screen against the fake only: its web page is served by this
 * device and nothing reaches Meta.
 */
class LoginScreenTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply {
        isLoggedIn = false
        hasHistory = false
    }

    private fun step(type: String, instructions: String = "", field: String = "", options: List<String> = emptyList()) =
        JSONObject()
            .put("type", type).put("id", type).put("instructions", instructions)
            .put("url", "").put("userAgent", "").put("waitForURLPattern", "").put("cookies", JSONArray())
            .put(
                "fields",
                if (field == "") JSONArray() else JSONArray().put(
                    JSONObject().put("id", field).put("name", field).put("type", "").put("pattern", "")
                        .put("options", JSONArray(options)),
                ),
            )
            .toString()

    private fun cookieStep(url: String, done: String = "") = JSONObject(step("cookies"))
        .put("url", url).put("userAgent", "Agent/1.0").put("waitForURLPattern", done)
        .put(
            "cookies",
            JSONArray().put(
                JSONObject().put("id", "xs").put("name", "xs").put("domain", "127.0.0.1").put("required", true),
            ),
        )
        .toString()

    private val choice = step("user_input", "Restore history?", "history", listOf("restore", "skip"))
    private val pin = step("user_input", "Enter your PIN", "pin")

    private fun enterPIN() {
        eventually { onView(withId(R.id.pin)).perform(replaceText("739184")) }
        onView(withText("Submit PIN")).perform(click())
    }

    private fun tap(text: String) = eventually { onView(withText(text)).perform(click()) }

    private fun shownCode(): String = eventually { shownCodeNow() }

    private fun shownCodeNow(): String {
        var code = ""
        onView(withId(R.id.login_code)).check { view, missing ->
            if (missing != null) throw missing
            code = (view as TextView).text.toString()
        }
        return code
    }

    /** The socket closes on a background thread, so the refusal may take a moment. */
    private fun refusesToConnect(code: String) = eventually {
        assertThrows(IOException::class.java) { connectLogin(code).close() }
    }

    private fun keepsScreenOn(screen: ActivityScenario<LoginActivity>): Boolean {
        var flags = 0
        screen.onActivity { flags = it.window.attributes.flags }
        return flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
    }

    /** Lets this process send in adb's place. */
    private fun sendingFromHere(test: () -> Unit) {
        val adbOnly = LoginActivity.allowSender
        LoginActivity.allowSender = { it == Process.myUid() }
        try {
            test()
        } finally {
            LoginActivity.allowSender = adbOnly
        }
    }

    @Test
    fun nothingLoadsBeforeTheChoice() {
        LocalServer().use { server ->
            fake.loginSteps.add { cookieStep(server.url("/")) }
            useFake(fake)
            launch<LoginActivity>().use { screen ->
                shows("In this app")
                SystemClock.sleep(1000)
                assertEquals(emptyList<Any>(), server.requests.toList())
                assertFalse(keepsScreenOn(screen))
                tap("From a computer")
                val code = shownCode()
                assertTrue(code, Regex("[0-9]{6}").matches(code))
                shows("On the computer, run scripts/send-login.py and type this code:")
                // A login that fails for want of a network halts the engine for good.
                shows("The phone must be online, or the login stops the app.")
                assertTrue(keepsScreenOn(screen))
                SystemClock.sleep(1000)
                assertEquals(emptyList<Any>(), server.requests.toList())
            }
        }
    }

    @Test
    fun aLoginFromTheComputerReachesTheEngine() = sendingFromHere {
        fake.loginSteps.addAll(listOf({ cookieStep("http://127.0.0.1:9/") }, { choice }))
        useFake(fake)
        launch<LoginActivity>().use { screen ->
            tap("From a computer")
            assertEquals("ok\n", sendLogin(shownCode(), """{"xs":"secret"}"""))
            shows("Restore")
            assertEquals("secret", JSONObject(fake.loginAnswers[0]).getString("xs"))
            assertEquals("Agent/1.0", fake.loginAgent)
            assertFalse(keepsScreenOn(screen))
        }
    }

    @Test
    fun aBadMessageSaysWhyAndAsksAgain() = sendingFromHere {
        fake.loginSteps.add { cookieStep("http://127.0.0.1:9/") }
        useFake(fake)
        launch<LoginActivity>().use {
            tap("From a computer")
            sendLogin(shownCode(), "not json")
            shows("The computer's message was not understood.")
            shows("From a computer")
            shows("In this app")
            assertEquals(emptyList<String>(), fake.loginAnswers.toList())
        }
    }

    @Test
    fun cancelClosesTheSocket() {
        fake.loginSteps.add { cookieStep("http://127.0.0.1:9/") }
        useFake(fake)
        launch<LoginActivity>().use { screen ->
            tap("From a computer")
            val first = shownCode()
            tap("Cancel")
            shows("In this app")
            refusesToConnect(first)
            assertFalse(keepsScreenOn(screen))
            tap("From a computer")
            assertNotEquals(first, shownCode())
        }
    }

    @Test
    fun leavingClosesTheSocket() {
        fake.loginSteps.add { cookieStep("http://127.0.0.1:9/") }
        useFake(fake)
        launch<LoginActivity>().use { screen ->
            tap("From a computer")
            val first = shownCode()
            screen.moveToState(Lifecycle.State.CREATED)
            refusesToConnect(first)
            screen.moveToState(Lifecycle.State.RESUMED)
            // The screen that stood in front is still closing, and it swallows a tap that comes too soon
            // while Espresso counts it as done: tap again until the code shows.
            val second = eventually {
                onView(withText("From a computer")).perform(click())
                shownCodeNow()
            }
            assertNotEquals(first, second)
        }
    }

    @Test
    fun aHaltClosesTheSocket() {
        fake.loginSteps.add { cookieStep("http://127.0.0.1:9/") }
        useFake(fake)
        launch<LoginActivity>().use { screen ->
            tap("From a computer")
            val code = shownCode()
            fake.halt("checkpoint")
            shows("Stopped: checkpoint. Nothing more is sent to Messenger.")
            eventually { onView(withId(R.id.login_code)).check(doesNotExist()) }
            refusesToConnect(code)
            assertFalse(keepsScreenOn(screen))
        }
    }

    @Test
    fun walksThroughTheStepsAndKeepsNoCookies() {
        // Only the page sets the cookie: an answer that arrives after the wipe, as for
        // the favicon, would set it again. aBusyPageLeavesNoCookie covers that.
        LocalServer(headersFor = { if (it == "/") listOf("Set-Cookie: xs=secret") else emptyList() }).use { server ->
            var cookieAtSubmit: String? = "not submitted"
            val submitCookies = {
                cookieAtSubmit = CookieManager.getInstance().getCookie("http://127.0.0.1/")
                choice
            }
            fake.loginSteps.addAll(listOf({ cookieStep(server.url("/")) }, submitCookies, { pin }, { step("complete") }))
            useFake(fake)
            launch<LoginActivity>().use { screen ->
                tap("In this app")
                tap("Restore")
                assertEquals("facebook", fake.loginFlow)
                assertEquals("Agent/1.0", fake.loginAgent)
                assertEquals("secret", JSONObject(fake.loginAnswers[0]).getString("xs"))
                // The web page is gone before the engine gets the cookies.
                assertNull(cookieAtSubmit)
                eventually { assertNull(CookieManager.getInstance().getCookie("http://127.0.0.1/")) }
                enterPIN()
                eventually { assertEquals(Lifecycle.State.DESTROYED, screen.state) }
                assertEquals(listOf("""{"history":"restore"}""", """{"pin":"739184"}"""), fake.loginAnswers.drop(1))
                assertEquals(1, fake.loginsStarted)
            }
        }
    }

    @Test
    fun aBusyPageLeavesNoCookie() {
        // The login finishes while answers that set the cookie keep arriving, as on a chat page.
        val page = "<script>for (let i = 0; i < 6; i++) (function ask() { fetch('/more').then(ask) })(); " +
            "setTimeout(() => history.pushState({}, '', '/done'), 500)</script>"
        val server = LocalServer(body = page, headersFor = { path ->
            if (path == "/more") listOf("Set-Cookie: xs=secret") else emptyList()
        })
        server.use {
            fake.loginSteps.addAll(listOf({ cookieStep(server.url("/"), "/done\$") }, { pin }))
            useFake(fake)
            launch<LoginActivity>().use {
                tap("In this app")
                shows("Enter your PIN")
                // Longer than the second wipe waits.
                SystemClock.sleep(2000)
                assertNull(CookieManager.getInstance().getCookie("http://127.0.0.1/"))
            }
        }
    }

    @Test
    fun aRefusedAnswerKeepsTheForm() {
        fake.loginSteps.addAll(listOf({ pin }, { error("the PIN is 6 digits") }))
        useFake(fake)
        launch<LoginActivity>().use {
            enterPIN()
            shows("the PIN is 6 digits")
            eventually { onView(withText("Skip history")).check(matches(isEnabled())) }
        }
    }

    @Test
    fun comingBackShowsTheSameStepWithoutANewLogin() {
        fake.loginSteps.add { pin }
        useFake(fake)
        launch<LoginActivity>().use { shows("Enter your PIN") }
        launch<LoginActivity>().use { shows("Enter your PIN") }
        assertEquals(1, fake.loginsStarted)
    }

    @Test
    fun aHaltEndsTheLogin() {
        fake.loginSteps.addAll(
            listOf({ pin }, { fake.haltedCode = "checkpoint"; error("stopped after an account warning") }),
        )
        useFake(fake)
        launch<LoginActivity>().use {
            enterPIN()
            shows("Stopped: checkpoint. Nothing more is sent to Messenger.")
            onView(withId(R.id.pin)).check(doesNotExist())
        }
        assertNull(Engine.pendingStep)
    }
}
