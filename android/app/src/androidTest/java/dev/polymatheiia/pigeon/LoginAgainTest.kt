package dev.polymatheiia.pigeon

import android.os.Process
import android.os.SystemClock
import android.widget.TextView
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Logging in again after the network stopped the login, against the fake only. */
class LoginAgainTest {
    @get:Rule val permission = notifications()

    private val fake = FakeEngineApi().apply { haltedCode = "logged-out" }
    private val adbOnly = LoginActivity.allowSender

    @Before fun sendFromHere() { LoginActivity.allowSender = { it == Process.myUid() } }
    @After fun restore() { LoginActivity.allowSender = adbOnly }

    private fun step(type: String) = JSONObject()
        .put("type", type).put("id", type).put("instructions", "")
        .put("url", "http://127.0.0.1:9/").put("userAgent", "Agent/1.0").put("waitForURLPattern", "")
        .put("cookies", JSONArray().put(JSONObject().put("id", "xs").put("name", "xs").put("domain", "127.0.0.1").put("required", true)))
        .put("fields", JSONArray())

    private val cookies = step("cookies").toString()
    private val choice = step("user_input").put(
        "fields",
        JSONArray().put(
            JSONObject().put("id", "history").put("name", "history").put("type", "").put("pattern", "")
                .put("options", JSONArray(listOf("restore", "skip"))),
        ),
    ).toString()

    private fun tap(text: String) = eventually { onView(withText(text)).perform(click()) }

    private fun sendFromTheComputer() {
        tap("From a computer")
        val code = eventually {
            var shown = ""
            onView(withId(R.id.login_code)).check { view, missing -> if (missing != null) throw missing; shown = (view as TextView).text.toString() }
            shown
        }
        sendLogin(code, """{"xs":"secret"}""")
    }

    @Test
    fun theBannersLogInAgainIsAButtonThatLeadsThroughTheLogin() {
        fake.loginSteps.addAll(listOf({ cookies }, { choice }))
        useFake(fake)
        launch<AccountsActivity>().use {
            tap("Log in to Messenger again")
            shows("From a computer")
            // A refresh of the stopped screen must not take the choice away.
            fake.halt("logged-out")
            SystemClock.sleep(500)
            shows("From a computer")
            sendFromTheComputer()
            shows("Restore")
            assertEquals(listOf(CHECKED_ACCOUNT), fake.loginConfirmations.toList())
            assertEquals("facebook", fake.loginFlow)
        }
    }

    @Test
    fun anAccountThatWantsACheckIsCheckedByTheOwnerFirst() {
        fake.haltedCode = "checkpoint"
        fake.loginSteps.add { cookies }
        useFake(fake)
        launch<LoginActivity>().use {
            shows("I checked the account")
            onView(withText("From a computer")).check(doesNotExist())
            assertEquals(0, fake.loginsStarted)
            tap("I checked the account")
            shows("From a computer")
            assertEquals(listOf(CHECKED_ACCOUNT), fake.loginConfirmations.toList())
        }
    }

    @Test
    fun aSuspendedAccountStartsNoLogin() {
        fake.haltedCode = "suspended"
        useFake(fake)
        launch<LoginActivity>().use {
            shows(Halts.banner("suspended", "Messenger").toString())
            SystemClock.sleep(500)
            assertEquals(0, fake.loginsStarted)
        }
    }

    @Test
    fun aNewWarningTakesTheLoginAway() {
        fake.loginSteps.add { cookies }
        useFake(fake)
        launch<LoginActivity>().use {
            shows("From a computer")
            fake.halt("suspended")
            eventually { onView(withText("From a computer")).check(doesNotExist()) }
        }
    }

    /** The engine refuses it before it reaches the network, and still waits for the right one. */
    @Test
    fun anotherAccountIsRefusedAndTheChoiceComesBack() {
        val refusal = "this is another account: log in with the one you used here before"
        fake.loginSteps.addAll(listOf({ cookies }, { error(refusal) }, { choice }))
        useFake(fake)
        launch<LoginActivity>().use {
            sendFromTheComputer()
            shows(refusal)
            sendFromTheComputer()
            shows("Restore")
        }
    }
}
