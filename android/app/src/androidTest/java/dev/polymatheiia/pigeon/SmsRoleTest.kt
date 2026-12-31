package dev.polymatheiia.pigeon

import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import android.provider.Telephony
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The switch is offered only by a build that can be the SMS app. Runs in both builds. */
@RunWith(AndroidJUnit4::class)
class SmsSwitchTest {
    @get:Rule val permission = notifications()

    @After
    fun stop() = Engine.reset()

    @Test
    fun settingsOffersTheSwitchOnlyInAGatedBuild() {
        useFake(FakeEngineApi())
        ActivityScenario.launch(SettingsActivity::class.java).use { screen ->
            screen.onActivity {
                val button = it.findViewById<TextView>(R.id.settings_sms)
                if (SmsRole.offered(it)) assertNotNull(button) else assertNull(button)
            }
        }
    }
}

/** The SMS role coming and going under open screens. */
@RunWith(AndroidJUnit4::class)
class SmsRoleTest {
    @get:Rule val permission = notifications()

    private val now = System.currentTimeMillis()
    private val number = "+1202559" + (now % 900 + 100) + "1"
    private val text = "kept $now"
    private val sent = mutableListOf<String>()
    private val pictures = mutableListOf<Uri>()
    private val mmsTransport = MmsSend.transport

    @Before
    fun start() {
        assumeSmsEmulator()
        holdSmsRole()
        Engine.reset()
        SmsSend.transport = { _: Context, _: String, parts: List<String>, _: Int, _: List<PendingIntent> -> sent += parts }
        MmsSend.transport = { pdu, _, _ -> pictures += pdu }
    }

    @After
    fun stop() {
        MmsSend.transport = mmsTransport
        Engine.reset()
        Engine.builtIn = { emptyList() }
        context.contentResolver.delete(Telephony.Sms.CONTENT_URI, "${Telephony.Sms.ADDRESS} = ?", arrayOf(number))
    }

    private fun withSms(): FakeEngineApi {
        val fake = FakeEngineApi().apply { addChat("c1", "Bob Example"); add("c1", "m1", "see you at six?", 1000) }
        useFake(fake)
        // The held role adds the SMS source by itself; a second one here would outlive the role.
        Engine.builtIn = { emptyList() }
        return fake
    }

    private fun thread() = Telephony.Threads.getOrCreateThreadId(context, number).toString()

    private fun bodies(): List<String> = context.contentResolver.query(
        Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.BODY),
        "${Telephony.Sms.ADDRESS} = ?", arrayOf(number), null,
    )!!.use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    /** As another app taking the role: the screen is not told, and the source goes as a screen would have it go. */
    private fun loseRole() {
        SmsRole.heldForTest = false
        Engine.refreshSms(context)
    }

    /** Bob and the number as one person; the text is the newer, so a reply goes by SMS. */
    private fun merged(fake: FakeEngineApi): PersonRow {
        putSms(number, "hello $now", now)
        val api = Engine.api(context)
        Engine.refreshSms(context)
        fake.linkChat("sms", thread(), false)
        fake.linkChats("messenger", "c1", "sms", thread())
        return Engine.inbox(api).rows(api).first.single { row -> row.members.any { it.key == ChatKey("sms", thread()) } }
    }

    private fun typeAndLoseRoleThenSend(screen: ActivityScenario<ThreadActivity>) {
        onView(withId(R.id.text)).perform(replaceText(text), closeSoftKeyboard())
        loseRole()
        onView(withId(R.id.send)).perform(click())
        val why = context.getString(R.string.sms_not_default)
        eventually {
            screen.onActivity {
                assertEquals(why, it.findViewById<TextView>(R.id.error).text.toString())
                assertEquals(text, it.findViewById<EditText>(R.id.text).text.toString())
            }
        }
    }

    @Test
    fun aSendAfterLosingTheRoleSaysWhy() {
        putSms(number, "hello $now", now)
        val fake = withSms()
        Engine.api(context)
        Engine.refreshSms(context)
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("sms", thread()), number)).use {
            shows("hello $now")
            typeAndLoseRoleThenSend(it)
        }
        assertEquals(emptyList<String>(), sent)
        assertEquals(listOf("hello $now"), bodies())
        assertEquals(emptyList<String>(), fake.sent)
    }

    @Test
    fun aSendInAMergedThreadAfterLosingTheRoleSaysWhy() {
        val fake = withSms()
        val row = merged(fake)
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.personIntent(context, row)).use {
            shows("hello $now")
            // A text is never where a reply goes by itself: the owner picks it.
            onView(withId(R.id.target)).perform(click())
            onView(withText("SMS")).inRoot(isDialog()).perform(click())
            typeAndLoseRoleThenSend(it)
        }
        assertEquals(emptyList<String>(), sent)
        // The words were for a text: they do not go out on another network by themselves.
        assertEquals(emptyList<String>(), fake.sent)
    }

    @Test
    fun takingTheRoleAwayHidesSmsAndKeepsTheStore() {
        putSms(number, "hello $now", now)
        withSms()
        openEngine()
        Engine.refreshSms(context)
        ActivityScenario.launch(ChatListActivity::class.java).use {
            shows(number)
            SmsRole.heldForTest = false
            // Nothing tells the app: the next screen to start finds out.
            it.moveToState(androidx.lifecycle.Lifecycle.State.CREATED)
            it.moveToState(androidx.lifecycle.Lifecycle.State.RESUMED)
            eventually { onView(withText(number)).check(doesNotExist()) }
            shows("Bob Example")
        }
        assertEquals(listOf("hello $now"), bodies())
    }

    @Test
    fun aMergedThreadNeverFallsBackToSms() {
        val fake = withSms()
        val row = merged(fake)
        fake.sendFailure = "it would not go"
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.personIntent(context, row)).use {
            shows("hello $now")
            onView(withId(R.id.target)).perform(click())
            onView(withText(Accounts.label("messenger"))).perform(click())
            onView(withId(R.id.text)).perform(replaceText(text), closeSoftKeyboard())
            onView(withId(R.id.send)).perform(click())
            eventually { it.onActivity { a -> assertTrue(a.findViewById<TextView>(R.id.error).text.isNotEmpty()) } }
        }
        assertEquals(emptyList<String>(), sent)
        assertEquals(emptyList<Uri>(), pictures)
        assertEquals(listOf("hello $now"), bodies())
    }

    private fun smsRows(api: EngineApi) =
        Engine.inbox(api).rows(api).first.filter { row -> row.members.any { it.key.network == "sms" } }

    @Test
    fun aLoadThatBeganBeforeTheRoleWentLeavesNoSms() {
        putSms(number, "hello $now", now)
        withSms()
        val api = Engine.api(context)
        Engine.refreshSms(context)
        val old = Engine.inbox(api)
        loseRole()
        old.rows(api)
        assertEquals(emptyList<PersonRow>(), smsRows(api))
    }

    @Test
    fun aReadUnderWayWhenTheRoleGoesLeavesNoSms() {
        putSms(number, "hello $now", now)
        val fake = withSms()
        val api = Engine.api(context)
        Engine.refreshSms(context)
        val telling = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        // Holds the load between reading the texts and telling the engine of them.
        val slow = object : EngineApi by fake {
            override fun networkChanged(network: String, chats: String) {
                if (network == "sms" && chats != "[]") {
                    telling.countDown()
                    goOn.await(10, TimeUnit.SECONDS)
                }
                fake.networkChanged(network, chats)
            }
        }
        val load = thread { Engine.inbox(slow).rows(slow) }
        assertTrue(telling.await(10, TimeUnit.SECONDS))
        val lose = thread { loseRole() }
        // Long enough to finish, if it does not wait for the load.
        lose.join(2000)
        goOn.countDown()
        load.join()
        lose.join()
        assertEquals(emptyList<PersonRow>(), smsRows(api))
    }

    @Test
    fun contactsAllowedLaterAreWatched() {
        withSms()
        // Before the source is made: it decides then whether to watch.
        SmsContacts.allowed = { false }
        openEngine()
        val api = Engine.api(context)
        Engine.refreshSms(context)
        fun source() = Engine.inbox(api).source("sms")
        val before = source()
        Engine.refreshSms(context)
        assertSame(before, source())
        SmsContacts.allowed = { true }
        Engine.refreshSms(context)
        assertNotSame(before, source())
    }
}
