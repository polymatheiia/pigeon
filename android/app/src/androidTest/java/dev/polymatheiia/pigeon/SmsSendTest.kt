package dev.polymatheiia.pigeon

import android.app.Activity
import android.app.PendingIntent
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Telephony
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(AndroidJUnit4::class)
class SmsSendTest {
    @get:Rule val permission = notifications()

    private class Handed(val address: String, val parts: List<String>, val subID: Int, val done: List<PendingIntent>)

    private val handed = CopyOnWriteArrayList<Handed>()

    // Numbers of this run only, so that a row left by another run cannot be taken for this one's.
    private val now = System.currentTimeMillis()
    private val number = "+1202557" + (now % 900 + 100) + "1"
    private val long = "word ".repeat(80) + now

    private val wasActive = SmsSend.active

    @Before
    fun start() {
        assumeSmsEmulator()
        holdSmsRole()
        Engine.reset()
        SmsSend.transport = { _, address, parts, subID, done -> handed += Handed(address, parts, subID, done) }
    }

    @After
    fun stop() {
        Engine.reset()
        Engine.builtIn = { emptyList() }
        SmsSend.active = wasActive
        Drafts.reset()
        context.contentResolver.delete(Telephony.Sms.CONTENT_URI, "${Telephony.Sms.ADDRESS} = ?", arrayOf(number))
    }

    private fun rows(): List<Pair<String, Int>> = context.contentResolver.query(
        Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms._ID, Telephony.Sms.TYPE),
        "${Telephony.Sms.ADDRESS} = ?", arrayOf(number), Telephony.Sms._ID,
    )!!.use { c -> buildList { while (c.moveToNext()) add("s" + c.getLong(0) to c.getInt(1)) } }

    private fun thread() = Telephony.Threads.getOrCreateThreadId(context, number).toString()
    private fun status() = SmsStore.page(context, thread(), 0, "").single().status
    private fun source() = SmsSource(context) { _, _ -> }

    private fun PendingIntent.sent() = send(Activity.RESULT_OK)
    private fun PendingIntent.refused() = send(android.telephony.SmsManager.RESULT_ERROR_GENERIC_FAILURE)

    @Test
    fun aLongTextIsSentOnlyWhenEveryPartIs() {
        val id = SmsSend.send(context, number, long)
        val out = handed.single()
        assertTrue("one part", out.parts.size > 1)
        assertEquals(long, out.parts.joinToString(""))
        assertEquals(out.parts.size, out.done.size)
        assertEquals(listOf(id to Telephony.Sms.MESSAGE_TYPE_OUTBOX), rows())
        out.done.dropLast(1).forEach { it.sent() }
        android.os.SystemClock.sleep(1000)
        assertEquals("pending", status())
        out.done.last().sent()
        eventually { assertEquals("sent", status()) }
    }

    @Test
    fun oneFailedPartFailsTheMessage() {
        SmsSend.send(context, number, long)
        val done = handed.single().done
        done[0].refused()
        eventually { assertEquals("failed", status()) }
        done.drop(1).forEach { it.sent() }
        android.os.SystemClock.sleep(1000)
        assertEquals("failed", status())
    }

    @Test
    fun aPendingMessageOlderThanTenMinutesReadsAsFailedAndIsNotSentAgain() {
        val id = SmsSend.send(context, number, "hello")
        val uri = ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, id.removePrefix("s").toLong())
        val old = ContentValues().apply { put(Telephony.Sms.DATE, System.currentTimeMillis() - 11 * 60_000) }
        context.contentResolver.update(uri, old, null, null)
        assertEquals("failed", status())
        assertEquals("failed", status())
        assertEquals(1, handed.size)
        // An answer that comes late still counts.
        handed.single().done.single().sent()
        eventually { assertEquals("sent", status()) }
    }

    @Test
    fun retrySendsOnceAndLeavesOneRow() {
        val id = SmsSend.send(context, number, "hello")
        handed.single().done.single().refused()
        eventually { assertEquals("failed", status()) }
        val again = source().retry(id)
        assertEquals(2, handed.size)
        assertEquals(listOf(again to Telephony.Sms.MESSAGE_TYPE_OUTBOX), rows())
        // The old one is gone: a second tap on it sends nothing.
        assertThrows(Exception::class.java) { source().retry(id) }
        assertThrows(Exception::class.java) { source().retry(again) }
        assertEquals(2, handed.size)
    }

    @Test
    fun aReplyUsesTheSimThatReceived() {
        // The emulator's own SIM: the store hides rows of a SIM the phone does not have.
        val sim = context.getSystemService(android.telephony.SubscriptionManager::class.java).activeSubscriptionInfoList!!.first().subscriptionId
        val values = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, number)
            put(Telephony.Sms.BODY, "which sim")
            put(Telephony.Sms.SUBSCRIPTION_ID, sim)
        }
        context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values)
        source().send(thread(), "this one")
        assertEquals(sim, handed.single().subID)
        assertEquals(number, handed.single().address)
    }

    @Test
    fun aNamedSenderCannotBeRepliedTo() {
        assertThrows(Exception::class.java) { SmsSend.send(context, "MYBANK", "hello") }
        assertEquals(0, handed.size)
    }

    @Test
    fun aNewNumberCanBeStartedAndWrittenTo() {
        val source = source()
        val person = source.search(number).single()
        assertEquals(number, person.id)
        assertTrue(source.search("Anna").isEmpty())
        val chat = source.startChat(person.id)
        assertEquals(number, source.chats().single { it.key.id == chat }.name)
        source.send(chat, "first words")
        assertEquals(number, handed.single().address)
    }

    @Test
    fun anSmsLinkOpensThatThread() {
        useFake(FakeEngineApi())
        Engine.builtIn = { c: Context -> Engine.smsSources(c) }
        val link = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:$number"))
            .setClass(context, SmsComposeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra("sms_body", "see you there")
        androidx.test.core.app.ActivityScenario.launchActivityForResult<SmsComposeActivity>(link).use {
            shows(number)
            eventually { onView(withId(R.id.text)).check(matches(withText("see you there"))) }
            assertEquals(0, handed.size)
        }
    }

    @Test
    fun theCallScreenReplyIsSent() {
        val reply = Intent("android.intent.action.RESPOND_VIA_MESSAGE", Uri.parse("smsto:$number"))
            .setClass(context, SmsRespondService::class.java)
            .putExtra(Intent.EXTRA_TEXT, "call you back")
        context.startService(reply)
        eventually { assertEquals(listOf("call you back"), handed.single().parts) }
    }

    private fun open(link: String, check: () -> Unit) {
        useFake(FakeEngineApi())
        Engine.builtIn = { c: Context -> Engine.smsSources(c) }
        val intent = Intent(Intent.ACTION_SENDTO, Uri.parse(link))
            .setClass(context, SmsComposeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        androidx.test.core.app.ActivityScenario.launchActivityForResult<SmsComposeActivity>(intent).use {
            shows(number)
            check()
        }
    }

    @Test
    fun aLinksBodyIsDecodedOnce() {
        open("sms:$number?body=a%26b%20100%2525%3F&x=1") {
            eventually { onView(withId(R.id.text)).check(matches(withText("a&b 100%25?"))) }
        }
    }

    @Test
    fun aLinkDoesNotReplaceUnsentWords() {
        Drafts.failed(Slot.Chat(ChatKey(NetworkKind.SMS.id, thread())), Drafts.Draft("my own words", null, null, null))
        open("sms:$number?body=from%20a%20page") {
            eventually { onView(withId(R.id.text)).check(matches(withText("my own words"))) }
        }
    }

    @Test
    fun aTextThePhoneWillNotTakeIsSaid() {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        manager.cancelAll()
        SmsSend.transport = { _, _, _, _, _ -> throw IllegalStateException("no radio") }
        SmsSend.send(context, number, "hello")
        assertEquals("failed", status())
        eventually { assertTrue(manager.activeNotifications.any { it.id == Notifier.SMS_NOT_SENT }) }
    }

    @Test
    fun aReplyToASimThatIsGoneUsesThePhonesChoice() {
        val sim = context.getSystemService(android.telephony.SubscriptionManager::class.java).activeSubscriptionInfoList!!.first().subscriptionId
        val values = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, number)
            put(Telephony.Sms.BODY, "old sim")
            put(Telephony.Sms.SUBSCRIPTION_ID, sim)
        }
        context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values)
        SmsSend.active = { _, _ -> false }
        SmsSend.send(context, number, "hello")
        assertEquals(-1, handed.single().subID)
    }

    @Test
    fun theAnswerForAPartDoesNotHoldTheMainThread() {
        SmsSend.send(context, number, "hello")
        val free = java.util.concurrent.CountDownLatch(1)
        // Held as a send holds it while it writes to the store.
        synchronized(SmsSend) {
            handed.single().done.single().sent()
            android.os.SystemClock.sleep(2000)
            android.os.Handler(android.os.Looper.getMainLooper()).post { free.countDown() }
            assertTrue("the main thread waits", free.await(3, java.util.concurrent.TimeUnit.SECONDS))
        }
        eventually { assertEquals("sent", status()) }
    }

    @Test
    fun aReplyStillGoingOutIsNotReportedAsUnsent() {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        manager.cancelAll()
        putSms(number, "are you there?", System.currentTimeMillis(), read = false)
        useFake(FakeEngineApi())
        Engine.builtIn = { c: Context -> Engine.smsSources(c) }
        var handed = false
        // The radio takes it and says nothing yet, as a picture message does for many seconds.
        SmsSend.transport = { _, _, _, _, _ -> handed = true }
        val key = Slot.Chat(ChatKey(NetworkKind.SMS.id, thread()))
        val reply = Intent(context, ReplyReceiver::class.java).setData(slotUri(key))
        android.app.RemoteInput.addResultsToIntent(
            arrayOf(android.app.RemoteInput.Builder(Notifier.REPLY).build()), reply,
            android.os.Bundle().apply { putCharSequence(Notifier.REPLY, "on my way") },
        )
        context.sendBroadcast(reply)
        eventually { assertTrue(handed) }
        // Longer than a reply waits for its answer.
        android.os.SystemClock.sleep(6000)
        val said = manager.activeNotifications.flatMap {
            it.notification.extras.getParcelableArray(android.app.Notification.EXTRA_MESSAGES).orEmpty().map { line ->
                (line as android.os.Bundle).getCharSequence("text").toString()
            }
        }
        val unsent = context.getString(R.string.notify_may_not_have_been_sent)
        assertEquals(emptyList<String>(), said.filter { it.startsWith(unsent) })
        // A reply reads the chat, one still going out included.
        val unread = context.contentResolver.query(
            android.provider.Telephony.Sms.CONTENT_URI, arrayOf("_id"), "thread_id = ? AND read = 0", arrayOf(thread()), null,
        )!!.use { it.count }
        assertEquals(0, unread)
    }

    @Test
    fun wordsFromALinkGoToTheScreenThatOpensNotOneAlreadyOpen() {
        val slot = Slot.Chat(ChatKey(NetworkKind.SMS.id, "drafts-test"))
        val open = mutableListOf<String>()
        val opened = mutableListOf<String>()
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val old = object : Drafts.Screen { override fun giveBack(draft: Drafts.Draft) { open += draft.text } }
            Drafts.attach(slot, old)
            Drafts.offer(slot, Drafts.Draft("from a page", null, null, null))
            val new = object : Drafts.Screen { override fun giveBack(draft: Drafts.Draft) { opened += draft.text } }
            Drafts.attach(slot, new)
            Drafts.detach(slot, new)
        }
        assertEquals(emptyList<String>(), open)
        assertEquals(listOf("from a page"), opened)
    }
}
