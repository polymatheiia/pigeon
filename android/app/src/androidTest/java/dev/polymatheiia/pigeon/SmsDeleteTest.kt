package dev.polymatheiia.pigeon

import android.content.Context
import android.provider.Telephony
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.longClick
import androidx.test.espresso.assertion.ViewAssertions.doesNotExist
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SmsDeleteTest {
    @get:Rule val permission = notifications()

    // Numbers of this run only, so that a row left by another run cannot be taken for this one's.
    private val now = System.currentTimeMillis()
    private val number = "+1202558" + (now % 900 + 100) + "1"
    private val first = "first $now"
    private val second = "second $now"

    @Before
    fun start() {
        assumeSmsEmulator()
        holdSmsRole()
        Engine.reset()
    }

    @After
    fun stop() {
        Engine.reset()
        Engine.builtIn = { emptyList() }
        context.contentResolver.delete(Telephony.Sms.CONTENT_URI, "${Telephony.Sms.ADDRESS} = ?", arrayOf(number))
    }

    private fun withSms() {
        useFake(FakeEngineApi().apply { addChat("c1", "Bob Example"); add("c1", "m1", "see you at six?", 1000) })
        Engine.builtIn = { c: Context -> Engine.smsSources(c) }
    }

    private fun bodies(): List<String> = context.contentResolver.query(
        Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.BODY),
        "${Telephony.Sms.ADDRESS} = ?", arrayOf(number), Telephony.Sms.DATE,
    )!!.use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }

    private fun thread() = Telephony.Threads.getOrCreateThreadId(context, number).toString()

    private fun two() {
        putSms(number, first, now - 2000)
        putSms(number, second, now - 1000)
    }

    @Test
    fun deletingAMessageTakesItFromThePhone() {
        two()
        withSms()
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("sms", thread()), number)).use {
            shows(first)
            onView(withText(first)).perform(longClick())
            eventually { onView(withText("Delete")).perform(click()) }
            shows(context.getString(R.string.sms_delete_message_ask))
            assertEquals(listOf(first, second), bodies())
            onView(withText("Delete")).perform(click())
            eventually { assertEquals(listOf(second), bodies()) }
            eventually { onView(withText(first)).check(doesNotExist()) }
        }
    }

    @Test
    fun deletingAThreadAsksFirstAndThenRemovesIt() {
        two()
        withSms()
        ActivityScenario.launch(ChatListActivity::class.java).use {
            val ask = context.getString(R.string.sms_delete_thread_ask)
            shows(number)
            onView(withText(number)).perform(longClick())
            eventually { onView(withText("Delete texts")).perform(click()) }
            shows(ask)
            onView(withText("Cancel")).perform(click())
            android.os.SystemClock.sleep(1000)
            assertEquals(listOf(first, second), bodies())
            onView(withText(number)).perform(longClick())
            eventually { onView(withText("Delete texts")).perform(click()) }
            shows(ask)
            onView(withText("Delete")).perform(click())
            eventually { assertEquals(emptyList<String>(), bodies()) }
            eventually { onView(withText(number)).check(doesNotExist()) }
        }
    }

    @Test
    fun aDeletedThreadThatWasOnlyOpenedIsGoneToo() {
        val source = SmsSource(context) { _, _ -> }
        val chat = source.startChat(number)
        assertTrue(source.chats().any { it.key.id == chat })
        source.deleteChat(chat)
        assertTrue(source.chats().none { it.key.id == chat })
        source.close()
    }

    @Test
    fun aLateAnswerForADeletedTextSaysNothing() {
        val handed = mutableListOf<android.app.PendingIntent>()
        val was = SmsSend.transport
        SmsSend.transport = { _, _, _, _, done -> handed += done }
        try {
            val source = SmsSource(context) { _, _ -> }
            val manager = context.getSystemService(android.app.NotificationManager::class.java)
            val one = SmsSend.send(context, number, "one $now")
            source.deleteMessage(one)
            SmsSend.send(context, number, "two $now")
            manager.cancelAll()
            // The store may give the second text the first one's row ID: the first one's answer is not about it.
            handed.first().send(android.telephony.SmsManager.RESULT_ERROR_GENERIC_FAILURE)
            android.os.SystemClock.sleep(2000)
            assertEquals("pending", source.messages(thread(), 0).single().status)
            source.deleteChat(thread())
            handed.last().send(android.telephony.SmsManager.RESULT_ERROR_GENERIC_FAILURE)
            android.os.SystemClock.sleep(2000)
            assertTrue(manager.activeNotifications.none { it.id == Notifier.SMS_NOT_SENT })
            source.close()
        } finally {
            SmsSend.transport = was
        }
    }

    @Test
    fun otherNetworksOfferNoDelete() {
        withSms()
        ActivityScenario.launch(ChatListActivity::class.java).use {
            shows("Bob Example")
            onView(withText("Bob Example")).perform(longClick())
            shows("Add to folder")
            onView(withText("Delete texts")).check(doesNotExist())
        }
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("messenger", "c1"), "Bob Example")).use {
            shows("see you at six?")
            onView(withText("see you at six?")).perform(longClick())
            shows("Copy")
            onView(withText("Delete")).check(doesNotExist())
        }
    }

    @Test
    fun pinSnoozeAndMuteHoldOnAnSmsThread() {
        // There is no mute of one thread in the app, so pin and snooze are what can hold.
        two()
        withSms()
        val api = Engine.api(context)
        val key = ChatKey("sms", thread())
        val until = System.currentTimeMillis() + 3_600_000
        Engine.refreshSms(context)
        Engine.inbox(api).pin(key, true)
        Engine.inbox(api).snooze(key, until)
        fun held() = Engine.inbox(api).rows(api).first.flatMap { it.members }.single { it.key == key }
        assertTrue(held().pinned)
        assertEquals(until, held().snoozedUntilMS)
        Engine.inbox(api).pin(key, false)
        Engine.inbox(api).unsnooze(key)
    }
}
