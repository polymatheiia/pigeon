package dev.polymatheiia.pigeon

import android.app.Activity
import android.app.PendingIntent
import android.content.ContentUris
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.provider.Telephony
import android.telephony.SmsManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.polymatheiia.pigeon.mms.pdu.PduBody
import dev.polymatheiia.pigeon.mms.pdu.PduComposer
import dev.polymatheiia.pigeon.mms.pdu.PduHeaders
import dev.polymatheiia.pigeon.mms.pdu.PduParser
import dev.polymatheiia.pigeon.mms.pdu.PduPart
import dev.polymatheiia.pigeon.mms.pdu.EncodedStringValue
import dev.polymatheiia.pigeon.mms.pdu.RetrieveConf
import dev.polymatheiia.pigeon.mms.pdu.SendReq
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import kotlin.random.Random

/** Picture and group messages going out. The network is stood in for: what would be handed to it is read here. */
@RunWith(AndroidJUnit4::class)
class MmsSendTest {
    @get:Rule val permission = notifications()

    private val transportWas = MmsSend.transport
    private val limitWas = MmsSend.carrierLimit
    private val ownWas = MmsReceive.ownNumbers
    private val downloadWas = MmsReceive.download
    private val acknowledgeWas = MmsReceive.acknowledge

    // Numbers of this run only, so that a row left by another run cannot be taken for this one's.
    private val now = System.currentTimeMillis()
    private val number = "+1202552" + (now % 9000 + 1000)
    private val third = "+1202551" + (now % 9000 + 1000)
    private val own = "+1202550" + (now % 9000 + 1000)
    private val words = "to you $now"

    private class Handed(val pdu: ByteArray, val done: PendingIntent)

    private val handed = mutableListOf<Handed>()
    private val threads = mutableSetOf<String>()

    @Before
    fun start() {
        assumeSmsEmulator()
        holdSmsRole()
        Engine.reset()
        MmsSend.transport = { pdu, done, _ ->
            handed += Handed(context.contentResolver.openInputStream(pdu)?.use { it.readBytes() } ?: pduFile(pdu.lastPathSegment!!), done)
        }
        MmsReceive.ownNumbers = { _, _ -> listOf(own) }
        MmsReceive.download = { _, _, _, _ -> }
        MmsReceive.acknowledge = { _, _, _ -> }
    }

    @After
    fun stop() {
        Engine.reset()
        MmsSend.transport = transportWas
        MmsSend.carrierLimit = limitWas
        MmsReceive.ownNumbers = ownWas
        MmsReceive.download = downloadWas
        MmsReceive.acknowledge = acknowledgeWas
        for (thread in threads) {
            context.contentResolver.delete(ContentUris.withAppendedId(Telephony.Threads.CONTENT_URI, thread.toLong()), null, null)
        }
    }

    private fun pduFile(name: String) = File(File(context.cacheDir, "mms-pdu"), name).readBytes()

    private fun source() = SmsSource(context) { _, _ -> }

    private fun sent(index: Int = 0) = PduParser(handed[index].pdu, true).parse() as SendReq

    private fun SendReq.numbers() = to.map { it.string.substringBefore("/TYPE=") }.toSet()

    private fun SendReq.parts(): List<PduPart> = (0 until body.partsNum).map { body.getPart(it) }

    private fun PduPart.type() = String(contentType)

    private fun alone(): String = SmsStore.threadFor(context, number).also { threads += it }

    private fun group(): String = source().createGroup("Us", listOf(number, third)).also { threads += it }

    private fun messages(thread: String) = SmsStore.page(context, thread, 0, "")

    private fun picture(side: Int, noise: Boolean): File {
        val pixels = IntArray(side * side) { if (noise) Random.nextInt() or -0x1000000 else -0x10000 }
        val bitmap = Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888)
        return File(context.cacheDir, "send-$now.png").apply {
            outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    /** As the app's screens hand a file over: sealed. */
    private fun sealed(plain: File): File = File(context.cacheDir, plain.name + Vault.SUFFIX).also { to ->
        Vault.write(context, to) { it.write(plain.readBytes()) }
    }

    @Test
    fun aSealedFileGoesOutAsWhatItHolds() {
        val plain = picture(16, noise = false)
        sendPicture(sealed(plain))
        assertTrue(sent().parts().single { it.type() == "image/png" }.data.contentEquals(plain.readBytes()))
    }

    @Test
    fun aSealedPictureOverTheLimitIsMadeSmaller() {
        MmsSend.carrierLimit = { _, _ -> 30_000 }
        sendPicture(sealed(picture(400, noise = true)))
        val data = sent().parts().single { it.type() == "image/jpeg" }.data
        assertTrue(BitmapFactory.decodeByteArray(data, 0, data.size) != null)
    }

    private fun blob(size: Int) = File(context.cacheDir, "send-$now.bin").apply { writeBytes(Random.nextBytes(size)) }

    private fun sendPicture(file: File) =
        source().sendFile(alone(), file.path, MediaKind.PHOTO, "image/png", "p.png", 0, 0, 0)

    /** A message of the group as it would arrive, with [to] as its receivers. */
    private fun incomingGroup(to: List<String>): String {
        val conf = RetrieveConf()
        conf.transactionId = "g$now".toByteArray()
        conf.from = EncodedStringValue(number)
        to.forEach { conf.addTo(EncodedStringValue(it)) }
        conf.date = now / 1000
        conf.contentType = "application/vnd.wap.multipart.mixed".toByteArray()
        conf.body = PduBody().apply {
            addPart(PduPart().apply {
                contentType = "text/plain".toByteArray()
                contentLocation = "t.txt".toByteArray()
                data = words.toByteArray()
            })
        }
        val row = MmsStore.insertWaiting(context, number, "g$now", "http://mmsc.invalid/g$now", -1, alone())
        MmsReceive.downloaded(context, "m$row", PduComposer(context, conf).make()!!)
        return SmsStore.threadOf(context, "m$row")!!.also { threads += it }
    }

    @Test
    fun theComposedPduParsesBack() {
        val file = picture(16, noise = false)
        val id = MmsSend.send(context, listOf(number), words, file, "image/png")
        alone()
        val pdu = sent()
        assertEquals(setOf(number), pdu.numbers())
        val parts = pdu.parts()
        assertEquals(listOf("text/plain", "image/png"), parts.map { it.type() })
        assertEquals(words, String(parts[0].data))
        assertEquals(file.readBytes().toList(), parts[1].data.toList())
        val message = messages(alone()).single()
        assertEquals(id, message.id)
        assertTrue(message.fromMe)
        assertEquals("pending", message.status)
        assertEquals(words, message.body)
        assertEquals(MediaKind.PHOTO, message.media!!.kind)
    }

    @Test
    fun aLargePictureIsScaledUnderTheCarriersLimit() {
        MmsSend.carrierLimit = { _, _ -> 100_000 }
        val file = picture(900, noise = true)
        assertTrue(file.length() > 100_000)
        sendPicture(file)
        assertTrue("${handed.single().pdu.size}", handed.single().pdu.size <= 100_000)
        val part = sent().parts().single()
        assertEquals("image/jpeg", part.type())
        assertTrue(BitmapFactory.decodeByteArray(part.data, 0, part.data.size) != null)
    }

    @Test
    fun aFileThatCannotFitIsRefusedWithTheReason() {
        MmsSend.carrierLimit = { _, _ -> 100_000 }
        val thread = alone()
        val refused = assertThrows(Exception::class.java) {
            source().sendFile(thread, blob(200_000).path, MediaKind.FILE, "application/octet-stream", "a.bin", 0, 0, 0)
        }
        assertEquals(context.getString(R.string.mms_too_large, 97), refused.message)
        assertEquals(0, handed.size)
        assertEquals(emptyList<Message>(), messages(thread))
    }

    @Test
    fun aGroupJustMadeIsListed() {
        val id = group()
        val chat = source().chats().single { it.key.id == id }
        assertTrue(chat.isGroup)
        assertTrue(chat.name, chat.name.contains(number) && chat.name.contains(third))
    }

    @Test
    fun aGroupTextGoesAsOneMms() {
        val id = group()
        source().send(id, words)
        assertEquals(1, handed.size)
        assertEquals(setOf(number, third), sent().numbers())
        assertEquals(words, String(sent().parts().single().data))
        val message = messages(id).single()
        assertTrue(message.fromMe)
        assertEquals("pending", message.status)
        assertEquals(words, message.body)
    }

    @Test
    fun aSentMessageReadsAsSent() {
        val id = group()
        source().send(id, words)
        handed.single().done.send(Activity.RESULT_OK)
        eventually { assertEquals("sent", messages(id).single().status) }
    }

    @Test
    fun aFailedSendReadsAsFailed() {
        val id = group()
        val first = source().send(id, words)
        handed.single().done.send(SmsManager.MMS_ERROR_UNSPECIFIED)
        eventually { assertEquals("failed", messages(id).single().status) }
        val again = source().retry(first)
        assertEquals(2, handed.size)
        assertEquals(setOf(number, third), sent(1).numbers())
        assertEquals(words, String(sent(1).parts().single().data))
        val message = messages(id).single()
        assertEquals(again, message.id)
        assertEquals("pending", message.status)
    }

    @Test
    fun aFailedPictureIsSentAgainWithItsFile() {
        val file = picture(16, noise = false)
        val first = sendPicture(file)
        handed.single().done.send(SmsManager.MMS_ERROR_UNSPECIFIED)
        eventually { assertEquals("failed", messages(alone()).single().status) }
        source().retry(first)
        assertEquals(file.readBytes().toList(), sent(1).parts().single().data.toList())
    }

    @Test
    fun theOwnNumberIsLeftOutOfAGroupReply() {
        MmsReceive.ownNumbers = { _, _ -> emptyList() }
        val id = incomingGroup(listOf(own, third))
        // The number became known since.
        MmsReceive.ownNumbers = { _, _ -> listOf(own) }
        source().send(id, words)
        assertEquals(setOf(number, third), sent().numbers())
        assertEquals(id, SmsStore.threadOf(context, messages(id).last().id))
    }

    @Test
    fun aGroupThatMayHoldTheOwnNumberIsNotWrittenTo() {
        MmsReceive.ownNumbers = { _, _ -> emptyList() }
        val id = incomingGroup(listOf(own, third))
        val refused = assertThrows(Exception::class.java) { source().send(id, "reply") }
        assertEquals(context.getString(R.string.mms_group_own_unknown), refused.message)
        assertEquals(0, handed.size)
    }

    @Test
    fun aGroupTheOwnerMadeIsWrittenToWithoutAnOwnNumber() {
        MmsReceive.ownNumbers = { _, _ -> emptyList() }
        source().send(group(), words)
        assertEquals(setOf(number, third), sent().numbers())
    }

    @Test
    fun aMessageTheCarrierRefusedReadsAsFailed() {
        val id = group()
        source().send(id, words)
        // m-send-conf, transaction "t", version 1.2, response status "unspecified error".
        val refusal = byteArrayOf(0x8C.toByte(), 0x81.toByte(), 0x98.toByte(), 't'.code.toByte(), 0, 0x8D.toByte(), 0x92.toByte(), 0x92.toByte(), 0x81.toByte())
        // The system took the request and hands back what the carrier answered.
        handed.single().done.send(context, Activity.RESULT_OK, Intent().putExtra(SmsManager.EXTRA_MMS_DATA, refusal))
        eventually { assertEquals("failed", messages(id).single().status) }
    }

    @Test
    fun aMessageThatCouldNotBeHandedOverReadsAsFailed() {
        MmsSend.transport = { _, _, _ -> error("no radio") }
        val id = group()
        source().send(id, words)
        assertEquals("failed", messages(id).single().status)
    }

    @Test
    fun aNumberWrittenWithSpacesGoesOutPlain() {
        val local = number.removePrefix("+1")
        val spaced = "+1 (${local.take(3)}) ${local.substring(3, 6)}-${local.drop(6)}"
        val thread = Telephony.Threads.getOrCreateThreadId(context, setOf(spaced, third)).toString()
        threads += thread
        MmsSend.send(context, listOf(spaced, third), words, null, null, thread)
        val pdu = String(handed.single().pdu, Charsets.ISO_8859_1)
        assertTrue(pdu, pdu.contains("$number/TYPE=PLMN"))
    }
}
