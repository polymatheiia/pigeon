package dev.polymatheiia.pigeon

import android.os.SystemClock
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CountDownLatch

private const val WARNING = "Link one new account at a time and leave two quiet weeks between them."

class WhatsAppLoginTest {
    @get:Rule val permission = notifications()

    private val messenger = FakeEngineApi()
    private val wa1 = FakeEngineApi().apply { isLoggedIn = false }
    private val wa2 = FakeEngineApi().apply { isLoggedIn = false }

    private fun step(type: String, display: String = "", data: String = "") = JSONObject()
        .put("type", type).put("id", type).put("instructions", "").put("url", "").put("userAgent", "")
        .put("waitForURLPattern", "").put("cookies", JSONArray())
        .put(
            "fields",
            if (type != "user_input") JSONArray() else JSONArray().put(
                JSONObject().put("id", "phone_number").put("name", "Phone number").put("type", "phone_number")
                    .put("pattern", "").put("options", JSONArray()),
            ),
        )
        .put("display", display).put("displayData", data)
        .toString()

    private val number = { step("user_input") }
    private val code = { step("display_and_wait", "code", "ABCD1234") }
    private val done = { step("complete") }

    @Before
    fun fresh() = wipeWhatsApp()

    @After
    fun clean() {
        Engine.reset()
        wipeWhatsApp()
    }

    private fun open(slot: String = "whatsapp1"): ActivityScenario<WhatsAppLoginActivity> {
        useWhatsApp(messenger, "whatsapp1" to wa1, "whatsapp2" to wa2)
        return ActivityScenario.launch(WhatsAppLoginActivity.intent(context, slot))
    }

    private fun typeNumberAndAsk(text: String = "+48 123 456 789") {
        eventually { onView(withId(R.id.wa_number)).perform(replaceText(text)) }
        onView(withId(R.id.wa_get_code)).perform(click())
    }

    @Test
    fun numberThenCodeShown() {
        wa1.loginSteps.addAll(listOf(number, code))
        wa1.whileWaiting = { Thread.sleep(60_000) }
        open().use {
            shows(WARNING)
            typeNumberAndAsk()
            shows("ABCD-1234")
            shows("On the phone: WhatsApp > Settings > Linked devices > Link a device > Link with phone number instead, then type this code.")
            assertEquals("phone", wa1.loginFlow)
            assertEquals(1, wa1.loginAnswers.size)
            assertEquals("+48 123 456 789", JSONObject(wa1.loginAnswers.single()).getString("phone_number"))
        }
    }

    @Test
    fun doubleTapAsksOnce() {
        val gate = CountDownLatch(1)
        val hold = CountDownLatch(1)
        wa1.inputGate = gate
        wa1.loginSteps.addAll(listOf(number, code))
        wa1.whileWaiting = { hold.await(20, java.util.concurrent.TimeUnit.SECONDS) }
        try {
            open().use {
                typeNumberAndAsk()
                // A second tap while the call is out.
                runCatching { onView(withId(R.id.wa_get_code)).perform(click()) }
                SystemClock.sleep(300)
                gate.countDown()
                shows("ABCD-1234")
                assertEquals(1, wa1.loginAnswers.size)
                assertEquals(1, wa1.loginsStarted)
            }
        } finally {
            hold.countDown()
        }
    }

    @Test
    fun blankNumberAsksNothing() {
        open().use {
            eventually { onView(withId(R.id.wa_get_code)).perform(click()) }
            shows("Enter the number with its country code, like +48123456789")
            SystemClock.sleep(500)
            assertEquals(0, wa1.loginsStarted)
            assertEquals(0, wa1.loginAnswers.size)
        }
    }

    @Test
    fun completeClosesAndAccountAppears() {
        wa1.loginSteps.addAll(listOf(number, code, done))
        wa1.accountName = "+48123456789"
        val scenario = open()
        scenario.use {
            typeNumberAndAsk()
            eventually { assertEquals(androidx.lifecycle.Lifecycle.State.DESTROYED, it.state) }
            assertEquals("WhatsApp 1 +48123456789", Engine.inbox(messenger).source("whatsapp1").label)
        }
    }

    @Test
    fun limitMessageIsShownAndNothingRepeats() {
        wa1.loginSteps.add(number)
        wa1.inputFailure = "too many pairing attempts: try again later after 14:30"
        open().use {
            typeNumberAndAsk()
            shows("too many pairing attempts: try again later after 14:30")
            shows("Try again")
            SystemClock.sleep(2000)
            assertEquals(1, wa1.loginAnswers.size)
            assertEquals(1, wa1.loginsStarted)

            // Back to the number, asking for nothing.
            onView(withText("Try again")).perform(click())
            shows(WARNING)
            SystemClock.sleep(500)
            assertEquals(1, wa1.loginAnswers.size)
        }
    }

    @Test
    fun anUnlinkedAccountIsLinkedAgainFromAccounts() {
        wa1.isLoggedIn = true
        wa1.accountName = "+48123456789"
        wa1.haltedCode = "wa-logged-out"
        wa1.loginSteps.addAll(listOf(number, code))
        wa1.whileWaiting = { Thread.sleep(60_000) }
        useWhatsApp(messenger, "whatsapp1" to wa1)
        launch<AccountsActivity>().use {
            eventually { onView(withText("Link WhatsApp again")).perform(click()) }
            // The number is known, and the warning about new accounts is not about this one.
            eventually { onView(withId(R.id.wa_number)).check(matches(withText("+48123456789"))) }
            onView(withText(WARNING)).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
            onView(withId(R.id.wa_get_code)).perform(click())
            shows("ABCD-1234")
            assertEquals(listOf(CHECKED_ACCOUNT), wa1.loginConfirmations.toList())
        }
    }

    @Test
    fun afterAFailedLinkTheAccountIsCheckedFirst() {
        wa1.haltedCode = "login-failed"
        open().use {
            eventually { onView(withText("I checked the account")).perform(click()) }
            eventually { onView(withId(R.id.wa_number)).check(matches(withText(""))) }
            assertEquals(0, wa1.loginsStarted)
        }
    }

    @Test
    fun aBannedAccountHasNoLinkButton() {
        wa1.isLoggedIn = true
        wa1.haltedCode = "wa-temporary-ban"
        useWhatsApp(messenger, "whatsapp1" to wa1)
        launch<AccountsActivity>().use {
            eventually { onView(withText(org.hamcrest.Matchers.containsString("is banned for a while"))).check(matches(withEffectiveVisibility(Visibility.VISIBLE))) }
            onView(withText(org.hamcrest.Matchers.startsWith("Link WhatsApp"))).check(androidx.test.espresso.assertion.ViewAssertions.doesNotExist())
        }
    }

    @Test
    fun leavingDuringWaitDoesNotCancel() {
        val gate = CountDownLatch(1)
        wa1.loginSteps.addAll(listOf(number, code, done))
        wa1.whileWaiting = { gate.await(20, java.util.concurrent.TimeUnit.SECONDS) }
        open().use {
            typeNumberAndAsk()
            shows("ABCD-1234")
            eventually { assertEquals(1, wa1.loginWaits) }
        }
        // The screen is gone; the wait is not.
        SystemClock.sleep(500)
        assertEquals(1, wa1.loginWaits)
        assertEquals(1, wa1.loginsStarted)

        ActivityScenario.launch<WhatsAppLoginActivity>(WhatsAppLoginActivity.intent(context, "whatsapp1")).use {
            shows("ABCD-1234")
            SystemClock.sleep(500)
            assertEquals("the same wait goes on", 1, wa1.loginWaits)
            assertEquals(1, wa1.loginsStarted)
            wa1.isLoggedIn = true
            gate.countDown()
            eventually { assertEquals(androidx.lifecycle.Lifecycle.State.DESTROYED, it.state) }
        }
    }

    @Test
    fun addingASecondAccountWarnsAndTheButtonStaysWhileASlotIsFree() {
        val fakes = mapOf("whatsapp1" to wa1, "whatsapp2" to wa2)
        useWhatsApp(messenger)
        Engine.whatsAppFactory = { _, slot ->
            { emit ->
                fakes.getValue(slot).also { it.listener = emit; it.network = slot }
                whatsAppSource(slot, fakes.getValue(slot))
            }
        }
        launch<AccountsActivity>().use {
            eventually { onView(withId(R.id.add_whatsapp)).check(matches(withEffectiveVisibility(Visibility.VISIBLE))) }
            onView(withId(R.id.add_whatsapp)).perform(click())
            shows(WARNING)
            pressBack()
            // Slots are free yet; the first account waits to be linked, and is the only one of its kind.
            shows("Link WhatsApp")
            eventually { onView(withId(R.id.add_whatsapp)).check(matches(withEffectiveVisibility(Visibility.VISIBLE))) }
            assertEquals(listOf("whatsapp1"), Accounts.added(context, NetworkKind.WHATSAPP))

            onView(withId(R.id.add_whatsapp)).perform(click())
            eventually { onView(withText("Add anyway")).perform(click()) }
            shows(WARNING)
            pressBack()
            shows("Link WhatsApp 2")
            eventually { onView(withId(R.id.add_whatsapp)).check(matches(withEffectiveVisibility(Visibility.VISIBLE))) }
            assertEquals(listOf("whatsapp1", "whatsapp2"), Accounts.added(context, NetworkKind.WHATSAPP))
        }
    }

    @Test
    fun secondAccountWarningShown() {
        open("whatsapp2").use {
            shows(WARNING)
            assertTrue(wa2.loginsStarted == 0 && wa1.loginsStarted == 0)
        }
    }
}
