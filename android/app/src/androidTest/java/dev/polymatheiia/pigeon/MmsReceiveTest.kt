package dev.polymatheiia.pigeon

import android.app.Notification
import android.app.NotificationManager
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Telephony
import android.view.View
import androidx.test.core.app.ActivityScenario
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.longClick
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.polymatheiia.pigeon.mms.pdu.CharacterSets
import dev.polymatheiia.pigeon.mms.pdu.EncodedStringValue
import dev.polymatheiia.pigeon.mms.pdu.PduBody
import dev.polymatheiia.pigeon.mms.pdu.PduComposer
import dev.polymatheiia.pigeon.mms.pdu.PduHeaders
import dev.polymatheiia.pigeon.mms.pdu.PduPart
import dev.polymatheiia.pigeon.mms.pdu.RetrieveConf
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import dev.polymatheiia.pigeon.mms.pdu.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

/** Picture messages that arrive. The network is stood in for: what it would fetch is built here. */
@RunWith(AndroidJUnit4::class)
class MmsReceiveTest {
    @get:Rule val permission = notifications()

    private val manager = context.getSystemService(NotificationManager::class.java)
    private val openWas = Engine.open
    private val downloadWas = MmsReceive.download
    private val acknowledgeWas = MmsReceive.acknowledge
    private val ownWas = MmsReceive.ownNumbers
    private val broken = File(context.filesDir, "mms-broken")
    private val waiting = File(context.filesDir, "mms-waiting")

    // Numbers of this run only, so that a row left by another run cannot be taken for this one's.
    private val now = System.currentTimeMillis()
    private val number = "+1202555" + (now % 9000 + 1000)
    private val third = "+1202554" + (now % 9000 + 1000)
    private val own = "+1202553" + (now % 9000 + 1000)
    private val tr = "t$now"
    private val words = "look at this $now"

    private val asked = mutableListOf<String>()
    private val smsWritten = mutableListOf<String>()

    @Before
    fun start() {
        assumeSmsEmulator()
        holdSmsRole()
        Engine.reset()
        MmsReceive.download = { url, _, _, _ -> asked += url }
        MmsReceive.acknowledge = { _, _, _ -> }
        MmsReceive.ownNumbers = { _, _ -> listOf(own) }
        MmsReceive.forgetDownloads()
        broken.deleteRecursively()
        waiting.deleteRecursively()
        AppSettings(context).lockedNotificationText = false
        manager.cancelAll()
    }

    @After
    fun stop() {
        if (!SmsRole.offered(context)) return
        Engine.reset()
        Engine.open = openWas
        Engine.builtIn = { emptyList() }
        MmsReceive.download = downloadWas
        MmsReceive.acknowledge = acknowledgeWas
        MmsReceive.ownNumbers = ownWas
        manager.cancelAll()
        broken.deleteRecursively()
        waiting.deleteRecursively()
        for (id in mine()) context.contentResolver.delete(ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, id), null, null)
        deleteSms(smsWritten)
    }

    private fun mine(): List<Long> = context.contentResolver.query(
        Telephony.Mms.CONTENT_URI, arrayOf(Telephony.Mms._ID), "${Telephony.Mms.TRANSACTION_ID} LIKE ?", arrayOf("$tr%"), null,
    )?.use { c -> generateSequence { if (c.moveToNext()) c.getLong(0) else null }.toList() }.orEmpty()

    /** M-Notification.ind, which the composer does not make. */
    private fun push(transaction: String = tr, from: String? = number, url: String = "http://mmsc.invalid/$transaction"): ByteArray {
        val out = ByteArrayOutputStream()
        fun text(value: String) { out.write(value.toByteArray()); out.write(0) }
        out.write(0x8c); out.write(0x82)
        out.write(0x98); text(transaction)
        out.write(0x8d); out.write(0x92)
        if (from == null) {
            // The "insert address" token: the sender is withheld.
            out.write(0x89); out.write(1); out.write(0x81)
        } else {
            val sender = "$from/TYPE=PLMN".toByteArray()
            out.write(0x89); out.write(sender.size + 2); out.write(0x80); out.write(sender); out.write(0)
        }
        out.write(0x8a); out.write(0x80)
        out.write(0x8e); out.write(2); out.write(4); out.write(0)
        out.write(0x88); out.write(5); out.write(0x81); out.write(3); out.write(1); out.write(0); out.write(0)
        out.write(0x83); text(url)
        return out.toByteArray()
    }

    private fun part(type: String, name: String, data: ByteArray) = PduPart().apply {
        contentType = type.toByteArray()
        contentLocation = name.toByteArray()
        contentId = "<$name>".toByteArray()
        if (type == "text/plain") charset = CharacterSets.UTF_8
        this.data = data
    }

    private val picture: ByteArray by lazy {
        val out = ByteArrayOutputStream()
        Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, out)
        out.toByteArray()
    }

    /** M-Retrieve.conf, as the carrier answers the download. */
    private fun conf(
        parts: List<PduPart> = listOf(part("text/plain", "t.txt", words.toByteArray()), part("image/png", "p.png", picture)),
        from: String = number, to: List<String> = listOf(own),
    ): ByteArray {
        val conf = RetrieveConf()
        conf.transactionId = tr.toByteArray()
        conf.from = EncodedStringValue(from)
        to.forEach { conf.addTo(EncodedStringValue(it)) }
        conf.date = now / 1000
        conf.contentType = "application/vnd.wap.multipart.related".toByteArray()
        conf.body = PduBody().apply { parts.forEach { addPart(it) } }
        return PduComposer(context, conf).make()!!
    }

    private fun source() = SmsSource(context) { _, _ -> }

    private fun threadOf(id: String) = SmsStore.threadOf(context, id)!!

    private fun page(id: String) = SmsStore.page(context, threadOf(id), 0, "")

    private fun arrive(pdu: ByteArray = conf()): String {
        val id = MmsReceive.notice(context, push(), -1)
        MmsReceive.downloaded(context, id, pdu)
        return id
    }

    @Test
    fun aRepeatedNoticeIsStoredOnce() {
        val id = MmsReceive.notice(context, push(), -1)
        assertTrue(id.startsWith("m"))
        assertEquals(id, MmsReceive.notice(context, push(), -1))
        assertEquals(1, mine().size)
        assertEquals(listOf("http://mmsc.invalid/$tr"), asked)
        assertEquals(emptyList<String>(), waiting.list().orEmpty().toList())
    }

    @Test
    fun theWaitingEntryIsStoredBeforeTheDownload() {
        var seen: List<Message> = emptyList()
        MmsReceive.download = { _, _, _, _ -> seen = page("m" + mine().single()) }
        MmsReceive.notice(context, push(), -1)
        val message = seen.single()
        assertEquals("pending", message.status)
        assertFalse(message.fromMe)
        assertEquals(context.getString(R.string.mms_downloading), message.body)
    }

    @Test
    fun aDownloadedMessageHasItsTextAndPicture() {
        val id = arrive()
        val message = page(id).single()
        assertEquals(id, message.id)
        assertEquals(words, message.body)
        assertEquals("", message.status)
        assertEquals(MediaKind.PHOTO, message.media!!.kind)
        assertEquals("image/png", message.media!!.mime)
        val path = source().fetch(message.id)
        assertArrayEquals(picture, Vault.open(context, File(path)).use { it.stream().readBytes() })
        // Open and Share hand the file out through the provider.
        val handed = VaultProvider.uri(context, File(path), "a.png", "image/png")
        assertArrayEquals(picture, context.contentResolver.openInputStream(handed)!!.use { it.readBytes() })
        val chat = SmsStore.threads(context).single { it.key.id == threadOf(id) }
        assertEquals(words, chat.preview)
        assertTrue(chat.unread)
        assertFalse(chat.isGroup)
        SmsStore.markRead(context, chat.key.id)
        assertFalse(SmsStore.threads(context).single { it.key.id == chat.key.id }.unread)
        assertTrue(SmsStore.search(context, words).any { it.messageID == id })
    }

    @Test
    fun everyPictureOfAMessageIsShown() {
        val id = arrive(conf(listOf(part("image/png", "a.png", picture), part("image/png", "b.png", picture))))
        val messages = page(id)
        assertEquals(2, messages.size)
        assertEquals(id, messages.first().id)
        assertTrue(messages.all { it.media?.kind == MediaKind.PHOTO })
        messages.forEach { assertTrue(File(source().fetch(it.id)).isFile) }
    }

    @Test
    fun aFailedDownloadOffersRetry() {
        val id = MmsReceive.notice(context, push(), -1)
        MmsReceive.failed(context, id)
        val message = page(id).single()
        assertEquals("failed", message.status)
        assertEquals(context.getString(R.string.mms_not_downloaded), message.body)
        assertEquals(id, source().retry(id))
        assertEquals(2, asked.size)
        assertEquals("pending", page(id).single().status)
    }

    @Test
    fun aDownloadThatDiedWithTheProcessOffersRetry() {
        val id = MmsReceive.notice(context, push(), -1)
        MmsReceive.forgetDownloads()
        assertEquals("failed", page(id).single().status)
    }

    @Test
    fun theFailedMessageHasARetryButtonOnTheScreen() {
        val id = MmsReceive.notice(context, push(), -1)
        MmsReceive.failed(context, id)
        useFake(FakeEngineApi())
        Engine.builtIn = { c: Context -> Engine.smsSources(c) }
        val key = ChatKey(NetworkKind.SMS.id, threadOf(id))
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, key, number)).use { screen ->
            eventually {
                var shown = false
                screen.onActivity { shown = it.findViewById<View>(R.id.retry)?.isShown == true }
                assertTrue("no retry button", shown)
            }
        }
    }

    @Test
    fun aGroupMessageLandsInTheGroupsThread() {
        val id = MmsReceive.notice(context, push(), -1)
        val alone = threadOf(id)
        MmsReceive.downloaded(context, id, conf(to = listOf(own, third)))
        val group = threadOf(id)
        assertTrue(group != alone)
        assertTrue(SmsStore.page(context, alone, 0, "").none { it.id == id })
        val chat = SmsStore.threads(context).single { it.key.id == group }
        assertTrue(chat.isGroup)
        assertEquals("", chat.phone)
        assertTrue(chat.name, chat.name.contains(number) && chat.name.contains(third) && !chat.name.contains(own))
        assertEquals(number, page(id).single().senderName)
    }

    @Test
    fun aMessageToOneNumberIsNoGroupWhenTheOwnNumberIsUnknown() {
        MmsReceive.ownNumbers = { _, _ -> emptyList() }
        val id = arrive()
        assertFalse(SmsStore.threads(context).single { it.key.id == threadOf(id) }.isGroup)
    }

    @Test
    fun smsAndMmsPageTogetherByTime() {
        val id = arrive()
        val thread = threadOf(id)
        val at = page(id).single().timestampMS
        val before = putSms(number, "before", at - 2000).also { smsWritten += it }
        val same = putSms(number, "same second", at).also { smsWritten += it }
        val after = putSms(number, "after", at + 2000).also { smsWritten += it }
        assertEquals(listOf(before, same, id, after), SmsStore.page(context, thread, 0, "").map { it.id })
        val paged = mutableListOf<Message>()
        while (true) {
            val first = paged.firstOrNull()
            val older = SmsStore.page(context, thread, first?.timestampMS ?: 0, first?.id.orEmpty(), 1)
            if (older.isEmpty()) break
            paged.addAll(0, older)
            check(paged.size < 10) { "the pages repeat: ${paged.map { it.id }}" }
        }
        assertEquals(listOf(before, same, id, after), paged.map { it.id })
    }

    @Test
    fun aBrokenPduIsKeptAndSaidNotCrashed() {
        val rubbish = byteArrayOf(1, 2, 3, 4)
        assertEquals("", MmsReceive.notice(context, rubbish, -1))
        val kept = broken.listFiles()!!.single()
        assertTrue(kept.name.endsWith(Vault.SUFFIX))
        assertFalse(kept.readBytes().contentEquals(rubbish))
        assertArrayEquals(rubbish, Vault.open(context, kept).use { it.stream().readBytes() })
        assertEquals(emptyList<String>(), waiting.list().orEmpty().toList())
        eventually { assertTrue(manager.activeNotifications.isNotEmpty()) }

        val id = MmsReceive.notice(context, push(), -1)
        MmsReceive.downloaded(context, id, rubbish)
        assertEquals("failed", page(id).single().status)
        assertEquals(2, broken.listFiles()!!.size)
    }

    @Test
    fun onlyTheNewestBrokenPdusAreKept() {
        repeat(25) { MmsReceive.notice(context, byteArrayOf(1, 2, 3, it.toByte()), -1) }
        assertEquals(20, broken.listFiles()!!.size)
    }

    @Test
    fun aMessageCutOffInsideItsLastPartIsNotTakenForWhole() {
        val whole = conf()
        val id = arrive(whole.copyOf(whole.size - 5))
        assertEquals("failed", page(id).single().status)
    }

    @Test
    fun aMessageWithTooManyPartsIsRefused() {
        val id = arrive(conf(parts = List(101) { part("image/png", "p$it.png", byteArrayOf(1)) }))
        assertEquals("failed", page(id).single().status)
    }

    @Test
    fun aMessageToTooManyPeopleIsRefusedRatherThanCutShort() {
        val id = arrive(conf(to = listOf(own) + List(100) { "+1202552" + (1000 + it) }))
        assertEquals("failed", page(id).single().status)
    }

    @Test
    fun aVeryLongFileNameIsShortenedAndKeepsItsEnding() {
        val id = arrive(conf(parts = listOf(part("image/png", "é".repeat(300) + ".png", picture))))
        val name = page(id).single().media!!.name
        assertTrue(name, name.toByteArray().size <= 200 && name.endsWith("é.png"))
    }

    @Test
    fun aStrayHighByteInBase64IsSkipped() {
        assertArrayEquals("abc".toByteArray(), Base64.decodeBase64("YWJj".toByteArray() + 0x80.toByte()))
    }

    @Test
    fun aPictureMessageNotifiesOnceAfterTheDownload() {
        useFake(FakeEngineApi())
        Engine.builtIn = { c: Context -> Engine.smsSources(c) }
        fun chats() = manager.activeNotifications.filter { it.id == Notifier.CHAT_NOTIFICATION }
        val id = MmsReceive.notice(context, push(), -1)
        Thread.sleep(1500)
        assertEquals(0, chats().size)
        MmsReceive.downloaded(context, id, conf())
        eventually { assertEquals(1, chats().size) }
        val posted = chats().single().notification
        // The quiet rule: no words of the message.
        assertFalse(posted.extras.toString().contains(words))
        MmsReceive.downloaded(context, id, conf())
        Thread.sleep(1500)
        assertEquals(1, chats().size)
        assertEquals(1, chats().single().notification.extras.getParcelableArray(Notification.EXTRA_MESSAGES)!!.size)
    }

    @Test
    fun aDownloadThatFailsIsSaidOnce() {
        useFake(FakeEngineApi())
        Engine.builtIn = { c: Context -> Engine.smsSources(c) }
        fun chats() = manager.activeNotifications.filter { it.id == Notifier.CHAT_NOTIFICATION }
        val id = MmsReceive.notice(context, push(), -1)
        MmsReceive.failed(context, id)
        eventually { assertEquals(1, chats().size) }
        manager.cancelAll()
        eventually { assertEquals(0, chats().size) }
        MmsReceive.retry(context, id)
        MmsReceive.failed(context, id)
        Thread.sleep(1500)
        assertEquals(0, chats().size)
    }

    @Test
    fun aNoticeKeptFromBeforeIsTakenInAtStart() {
        waiting.mkdirs()
        val kept = File(waiting, "0a1b.pdu")
        kept.writeBytes(push())
        MmsReceive.processWaiting(context)
        assertFalse(kept.exists())
        assertEquals(1, mine().size)
        assertEquals(1, asked.size)
    }

    @Test
    fun deletingAPictureMessageRemovesItAndItsFiles() {
        val id = arrive()
        val thread = threadOf(id)
        val path = source().fetch(id)
        source().deleteMessage(id)
        assertEquals(emptyList<Long>(), mine())
        assertFalse(File(path).exists())
        val again = arrive()
        SmsStore.deleteThread(context, threadOf(again))
        assertEquals(emptyList<Long>(), mine())
        assertTrue(SmsStore.threads(context).none { it.key.id == thread })
    }

    @Test
    fun aDownloadCutOffIsAskedForAgainAtStart() {
        val id = MmsReceive.notice(context, push(), -1)
        // The phone restarted: no answer is coming, and nothing was said yet.
        MmsReceive.forgetDownloads()
        MmsReceive.processWaiting(context)
        assertEquals(2, asked.size)
        assertEquals("pending", page(id).single().status)
    }

    @Test
    fun aDownloadThatWasSaidToFailWaitsForTheOwner() {
        val id = MmsReceive.notice(context, push(), -1)
        MmsReceive.failed(context, id)
        MmsReceive.forgetDownloads()
        MmsReceive.processWaiting(context)
        assertEquals(1, asked.size)
    }

    @Test
    fun aRepeatedNoticeAsksAgainForADownloadThatWasCutOff() {
        val id = MmsReceive.notice(context, push(), -1)
        MmsReceive.forgetDownloads()
        assertEquals(id, MmsReceive.notice(context, push(), -1))
        assertEquals(2, asked.size)
        assertEquals(1, mine().size)
    }

    @Test
    fun aMessageReadWhileItDownloadedIsUnreadWhenItArrives() {
        val id = MmsReceive.notice(context, push(), -1)
        SmsStore.markRead(context, threadOf(id))
        MmsReceive.downloaded(context, id, conf())
        assertTrue(SmsStore.threads(context).single { it.key.id == threadOf(id) }.unread)
    }

    @Test
    fun aMessageTheStoreDidNotTakeIsNotAcknowledged() {
        var acknowledged = 0
        MmsReceive.acknowledge = { _, _, _ -> acknowledged++ }
        val id = MmsReceive.notice(context, push(), -1)
        // Deleted under the download's feet; this is asked between finding the entry and writing to it.
        MmsReceive.ownNumbers = { _, _ -> MmsStore.delete(context, MmsStore.rowOf(id)); listOf(own) }
        runCatching { MmsReceive.downloaded(context, id, conf(to = listOf(own, third))) }
        assertEquals(0, acknowledged)
    }

    @Test
    fun aSlowNotificationDoesNotHoldUpTheNextNotice() {
        val release = CountDownLatch(1)
        Engine.open = { _, _ -> release.await(); error("no engine") }
        val id = MmsReceive.notice(context, push(), -1)
        val telling = thread { MmsReceive.failed(context, id) }
        Thread.sleep(500)
        val from = System.currentTimeMillis()
        MmsReceive.notice(context, push(transaction = "$tr-2"), -1)
        val took = System.currentTimeMillis() - from
        release.countDown()
        telling.join()
        assertTrue("waited $took ms", took < 2000)
    }

    @Test
    fun aHiddenSenderIsUnknown() {
        val id = MmsReceive.notice(context, push(from = null), -1)
        assertEquals(context.getString(R.string.mms_unknown_sender), MmsStore.sender(context, MmsStore.rowOf(id)))
    }

    @Test
    fun forgettingAMessageForgetsThatItWasRetried() {
        val id = MmsReceive.notice(context, push(), -1)
        MmsReceive.failed(context, id)
        MmsReceive.retry(context, id)
        val row = MmsStore.rowOf(id)
        MmsReceive.forget(context, row)
        assertFalse(context.getSharedPreferences("mms", Context.MODE_PRIVATE).contains("$row:manual"))
    }

    @Test
    fun deletingAPictureMessageSaysTheWholeMessageGoes() {
        val id = arrive()
        useFake(FakeEngineApi())
        Engine.builtIn = { c: Context -> Engine.smsSources(c) }
        ActivityScenario.launch<ThreadActivity>(ThreadActivity.intent(context, ChatKey("sms", threadOf(id)), number)).use {
            shows(words)
            onView(withText(words)).perform(longClick())
            eventually { onView(withText("Delete")).perform(click()) }
            shows(context.getString(R.string.sms_delete_picture_ask))
        }
    }

    /** The real download: the system must be able to write to the address it is given, and answer to the app. */
    @Test
    fun theSystemsDownloadAnswersAFailure() {
        MmsReceive.download = downloadWas
        val id = MmsReceive.notice(context, push(url = "http://127.0.0.1:9/nothing"), -1)
        val until = System.currentTimeMillis() + 120_000
        while (page(id).single().status == "pending" && System.currentTimeMillis() < until) Thread.sleep(500)
        assertEquals("failed", page(id).single().status)
        // Answered, not merely given up on: the receiver ran.
        assertTrue(MmsReceive.answered(context, id))
    }

    @Test
    fun aNoticeThatCannotBeKeptIsSaid() {
        val manager = context.getSystemService(android.app.NotificationManager::class.java)
        manager.cancelAll()
        // A file where the directory of waiting notices goes: nothing can be written there, as on a full disk.
        val dir = java.io.File(context.filesDir, "mms-waiting")
        dir.deleteRecursively()
        dir.writeText("in the way")
        try {
            MmsReceive.arrived(context, byteArrayOf(1, 2, 3), -1)
        } finally {
            dir.delete()
        }
        eventually { assertTrue(manager.activeNotifications.any { it.id == Notifier.SMS_NOT_SAVED }) }
    }
}
