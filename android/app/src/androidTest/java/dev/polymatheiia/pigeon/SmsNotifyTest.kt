package dev.polymatheiia.pigeon

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import android.provider.Telephony
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.CountDownLatch

@RunWith(AndroidJUnit4::class)
class SmsNotifyTest {
    @get:Rule val permission = notifications()

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val written = mutableListOf<String>()
    private val openWas = Engine.open
    private val release = CountDownLatch(1)
    private val unsaved = File(context.filesDir, "sms-unsaved")

    // Numbers of this run only, so that a row left by another run cannot be taken for this one's.
    private val now = System.currentTimeMillis()
    private val number = "+1202556" + (now % 900 + 100) + "1"
    private val other = "+1202556" + (now % 900 + 100) + "2"
    private val words = "the code is $now"

    @Before
    fun start() {
        assumeSmsEmulator()
        holdSmsRole()
        Engine.reset()
        AppSettings(context).lockedNotificationText = false
        unsaved.deleteRecursively()
        manager.cancelAll()
        // The engine's service from an earlier test keeps its own, which cannot be cancelled.
        eventually { assertEquals(0, manager.activeNotifications.count { it.notification.flags and Notification.FLAG_FOREGROUND_SERVICE == 0 }) }
    }

    @After
    fun stop() {
        release.countDown()
        Engine.reset()
        Engine.open = openWas
        Engine.builtIn = { emptyList() }
        AppSettings(context).lockedNotificationText = false
        manager.cancelAll()
        unsaved.deleteRecursively()
        // Also what a failed write stored later, which has no id here.
        context.contentResolver.delete(
            Telephony.Sms.CONTENT_URI, "${Telephony.Sms.ADDRESS} IN (?, ?)", arrayOf(number, other),
        )
        deleteSms(written)
    }

    private fun workingEngine(): FakeEngineApi {
        val fake = FakeEngineApi()
        useFake(fake)
        Engine.builtIn = { c: Context -> Engine.smsSources(c) }
        return fake
    }

    private fun receive(from: String = number, body: String = words): String? =
        SmsReceive.handle(context, listOf(Incoming(from, body, now, -1)))?.also { written += it }

    private fun chats() = manager.activeNotifications.filter { it.id == Notifier.CHAT_NOTIFICATION }

    private fun lines(notification: Notification): List<String> =
        notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES).orEmpty()
            .map { (it as Bundle).getCharSequence("text").toString() }

    private fun threadOf(id: String): String = context.contentResolver.query(
        Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.THREAD_ID), "${Telephony.Sms._ID} = ?", arrayOf(id.removePrefix("s")), null,
    )!!.use { check(it.moveToFirst()); it.getString(0) }

    private fun assertPlain(id: String) {
        val posted = chats().single()
        assertEquals("um://chat/sms/${threadOf(id)}", addressOfTag(posted.tag))
        assertEquals(listOf(context.getString(R.string.notify_new_message)), lines(posted.notification))
        assertFalse(posted.notification.extras.toString().contains(words))
    }

    @Test
    fun aTextNotifiesWhenTheEngineDoesNotOpen() {
        Engine.open = { _, _ -> error("no engine") }
        val id = receive()!!
        eventually { assertPlain(id) }
    }

    @Test
    fun aTextNotifiesWhenTheEngineIsSlowToOpen() {
        Engine.open = { _, _ -> release.await(); error("no engine") }
        val id = receive()!!
        eventually { assertPlain(id) }
    }

    @Test
    fun aTextNotifiesOnceAndQuietlyByDefault() {
        workingEngine()
        val id = receive()!!
        eventually { assertPlain(id) }
        engineIdle()
        assertPlain(id)
    }

    @Test
    fun theTextIsShownWhenTheOwnerAskedForIt() {
        showTextInNotifications()
        workingEngine()
        receive()
        eventually { assertEquals(listOf(words), lines(chats().single().notification)) }
    }

    @Test
    fun aSnoozedThreadStaysSilent() {
        val fake = workingEngine()
        val old = putSms(number, "earlier", now - 1000).also { written += it }
        openEngine()
        fake.snooze("sms", threadOf(old), fake.nowMS + 3_600_000)
        receive()
        engineIdle()
        // A second one that is not snoozed: once it shows, the first has been looked at.
        val shown = receive(other, "from somebody else")!!
        eventually { assertEquals(listOf("um://chat/sms/${threadOf(shown)}"), chats().map { addressOfTag(it.tag) }) }
    }

    @Test
    fun aFailedWriteStillNotifiesAndIsStoredAtNextStart() {
        workingEngine()
        SmsStore.failWrites = true
        assertNull(receive())
        val notice = context.getString(R.string.sms_not_saved)
        eventually {
            val titles = manager.activeNotifications.map { it.notification.extras.getCharSequence(Notification.EXTRA_TITLE).toString() }
            assertTrue("$titles", notice in titles)
        }
        assertEquals(1, unsaved.listFiles()!!.size)
        SmsStore.failWrites = false

        // Not the SMS app: nothing can be stored, and the text is kept.
        SmsRole.heldForTest = false
        SmsReceive.retryUnsaved(context)
        assertEquals(1, unsaved.listFiles()!!.size)

        SmsRole.heldForTest = null
        SmsReceive.retryUnsaved(context)
        assertEquals(0, unsaved.listFiles().orEmpty().size)
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.BODY, Telephony.Sms.DATE),
            "${Telephony.Sms.ADDRESS} = ?", arrayOf(number), null,
        )!!.use {
            assertTrue(it.moveToFirst())
            assertEquals(words, it.getString(0))
            assertEquals(1, it.count)
        }
    }
}
