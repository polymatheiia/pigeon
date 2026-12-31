package dev.polymatheiia.pigeon

import android.app.PendingIntent
import android.provider.Telephony
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Which SIM a text goes from on a phone with two. No emulator has two, so the list of SIMs is faked. Android's store
 * takes no row for a SIM the phone lacks, so only SIM 1, which the emulator has, ever reaches it.
 */
@RunWith(AndroidJUnit4::class)
class SmsSimTest {
    @get:Rule val permission = notifications()

    private val handed = CopyOnWriteArrayList<Int>()
    private val now = System.currentTimeMillis()
    private val number = "+1202558" + (now % 900 + 100) + "1"
    private val written = mutableListOf<String>()

    @Before
    fun start() {
        assumeSmsEmulator()
        holdSmsRole()
        Engine.reset()
        SmsSend.transport = { _, _, _, subID, _ -> handed += subID }
        SmsSend.active = { _, subID -> subID == 1 || subID == 2 }
        SmsSend.sims = { listOf(SmsSend.Sim(2, "Home"), SmsSend.Sim(1, "Work")) }
        SmsSend.defaultSim = { -1 }
    }

    @After
    fun stop() {
        Engine.reset()
        Engine.builtIn = { emptyList() }
        Drafts.reset()
        context.contentResolver.delete(Telephony.Sms.CONTENT_URI, "${Telephony.Sms.ADDRESS} = ?", arrayOf(number))
    }

    private fun thread() = Telephony.Threads.getOrCreateThreadId(context, number).toString()

    private fun received(sub: Int, atMS: Long) {
        val values = android.content.ContentValues().apply {
            put(Telephony.Sms.ADDRESS, number)
            put(Telephony.Sms.BODY, "hello")
            put(Telephony.Sms.DATE, atMS)
            put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
            put(Telephony.Sms.SUBSCRIPTION_ID, sub)
            put(Telephony.Sms.READ, 1)
            put(Telephony.Sms.SEEN, 1)
        }
        context.contentResolver.insert(Telephony.Sms.CONTENT_URI, values)
    }

    private fun sentFrom(): Int {
        SmsSend.send(context, number, "reply")
        return handed.last()
    }

    private fun from() = SmsSend.subFor(context, thread())

    @Test
    fun aReplyGoesFromTheSimTheLastMessageCameTo() {
        received(1, now - 1000)
        assertEquals(1, sentFrom())
    }

    @Test
    fun aNewThreadUsesThePhonesDefaultAndTheFirstSimWithoutOne() {
        assertEquals(2, from())
        SmsSend.defaultSim = { 1 }
        assertEquals(1, sentFrom())
    }

    @Test
    fun theOwnersChoiceWinsUntilANewerMessageArrives() {
        received(1, now - 2000)
        SmsSend.pick(context, thread(), 2)
        assertEquals(2, from())
        assertEquals(2, from())
        received(1, now - 1000)
        assertEquals(1, from())
    }

    @Test
    fun aChosenSimThatIsGoneIsNotUsed() {
        received(1, now - 1000)
        SmsSend.pick(context, thread(), 7)
        assertEquals(1, from())
    }

    @Test
    fun theThreadNamesTheSimAndSendsFromTheOneChosen() {
        received(-1, now - 1000)
        val id = thread()
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("sms", id), "n")).use {
            eventually { onView(withId(R.id.sim)).check(matches(withText("Home"))) }
            onView(withId(R.id.sim)).perform(click())
            onView(withText("Work")).perform(click())
            eventually { onView(withId(R.id.sim)).check(matches(withText("Work"))) }
            onView(withId(R.id.text)).perform(replaceText("from work"))
            onView(withId(R.id.send)).perform(click())
            eventually { assertEquals(listOf(1), handed.toList()) }
        }
    }

    @Test
    fun aPhoneWithOneSimShowsNoChooser() {
        SmsSend.sims = { listOf(SmsSend.Sim(1, "Work")) }
        received(1, now - 1000)
        val id = thread()
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("sms", id), "n")).use {
            eventually { onView(withText("hello")).check(matches(withEffectiveVisibility(Visibility.VISIBLE))) }
            onView(withId(R.id.sim)).check(matches(withEffectiveVisibility(Visibility.GONE)))
            assertEquals(1, sentFrom())
        }
    }
}
