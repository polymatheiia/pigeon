package dev.polymatheiia.pigeon

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.provider.Telephony
import android.telephony.SmsManager
import android.telephony.PhoneNumberUtils
import android.util.Log
import dev.polymatheiia.pigeon.mms.pdu.EncodedStringValue
import dev.polymatheiia.pigeon.mms.pdu.PduBody
import dev.polymatheiia.pigeon.mms.pdu.PduComposer
import dev.polymatheiia.pigeon.mms.pdu.PduHeaders
import dev.polymatheiia.pigeon.mms.pdu.PduParser
import dev.polymatheiia.pigeon.mms.pdu.PduPart
import dev.polymatheiia.pigeon.mms.pdu.SendConf
import dev.polymatheiia.pigeon.mms.pdu.SendReq
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import kotlin.concurrent.thread

/** Picture and group messages going out. Nothing here sends without the owner asking, and nothing is sent twice. */
object MmsSend {
    /** Hands the composed message to the phone. Tests put a fake here. */
    var transport: (pdu: Uri, done: PendingIntent, subID: Int) -> Unit = { pdu, done, subID ->
        manager(app, subID).sendMultimediaMessage(app, pdu, null, null, done)
    }

    /** The largest message the carrier takes, in bytes. Tests put a fake here. */
    var carrierLimit: (context: Context, subID: Int) -> Int = { context, subID ->
        runCatching { manager(context, subID).carrierConfigValues.getInt(SmsManager.MMS_CONFIG_MAX_MESSAGE_SIZE) }
            .getOrDefault(0).takeIf { it > 0 } ?: DEFAULT_LIMIT
    }

    private const val DEFAULT_LIMIT = 300 * 1024
    /** Left of the limit for the headers. */
    private const val HEADERS = 2 * 1024
    private const val TAG = "MmsSend"

    /** The application's, set before the transport is asked. */
    private lateinit var app: Context

    private class Attachment(val type: String, val name: String, val data: ByteArray)

    private fun state(context: Context) = context.getSharedPreferences("mms-sending", Context.MODE_PRIVATE)

    /**
     * Writes the message to the store as pending and hands it over. Returns its id; how it ends is in its status.
     * Throws, with nothing stored, what cannot be sent. Never on the main thread.
     */
    @Synchronized
    fun send(
        context: Context, to: List<String>, text: String, file: File?, mime: String?,
        threadID: String = Telephony.Threads.getOrCreateThreadId(context, to.toSet()).toString(),
    ): String {
        check(SmsRole.held(context)) { context.getString(R.string.sms_not_default) }
        require(to.isNotEmpty() && to.all(SmsStore::isNumber)) { context.getString(R.string.sms_no_reply) }
        val subID = SmsSend.subFor(context, threadID)
        val limit = carrierLimit(context, subID)
        val words = text.toByteArray()
        val attached = file?.let { attach(context, it, mime.orEmpty(), limit - HEADERS - words.size, limit) }
        if (words.size > limit - HEADERS) refuse(context, limit)

        val body = PduBody()
        if (text.isNotEmpty()) body.addPart(part("text/plain", "text.txt", words))
        attached?.let { body.addPart(part(it.type, it.name, it.data)) }
        return write(context, to, subID, threadID, body)
    }

    private fun refuse(context: Context, limit: Int): Nothing =
        throw IllegalArgumentException(context.getString(R.string.mms_too_large, limit / 1024))

    private fun part(type: String, name: String, data: ByteArray) = PduPart().apply {
        contentType = type.toByteArray()
        contentLocation = name.toByteArray()
        contentId = "<$name>".toByteArray()
        if (type == "text/plain") charset = dev.polymatheiia.pigeon.mms.pdu.CharacterSets.UTF_8
        this.data = data
    }

    /** The file as it goes: as it is where it fits, a picture made smaller where it does not. */
    private fun attach(context: Context, file: File, mime: String, room: Int, limit: Int): Attachment {
        val type = mime.lowercase().ifEmpty { "application/octet-stream" }
        val extension = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(type) ?: "bin"
        // What the app's screens hand over is sealed: it goes out as what it holds.
        Vault.open(context, file).use { if (it.size <= room) return Attachment(type, "file.$extension", it.stream().readBytes()) }
        // A moving picture made still would not be what was chosen.
        if (!type.startsWith("image/") || type == "image/gif") refuse(context, limit)
        val smaller = runCatching { scaled(Vault.open(context, file).stream().use { it.readBytes() }, room) }.getOrNull() ?: refuse(context, limit)
        return Attachment("image/jpeg", "file.jpg", smaller)
    }

    /** A JPEG of the picture that is at most [room] bytes, or null. */
    private fun scaled(picture: ByteArray, room: Int): ByteArray? {
        var side = 1600
        while (side >= 80) {
            val decoded = ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(picture))) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val longest = maxOf(info.size.width, info.size.height)
                if (longest > side) {
                    decoder.setTargetSize(
                        maxOf(1, info.size.width * side / longest), maxOf(1, info.size.height * side / longest),
                    )
                }
            }
            // A JPEG has no see-through parts: without a ground they would turn black.
            val flat = Bitmap.createBitmap(decoded.width, decoded.height, Bitmap.Config.ARGB_8888)
            Canvas(flat).apply { drawColor(Color.WHITE); drawBitmap(decoded, 0f, 0f, null) }
            for (quality in intArrayOf(85, 70, 55)) {
                val out = ByteArrayOutputStream()
                flat.compress(Bitmap.CompressFormat.JPEG, quality, out)
                if (out.size() <= room) return out.toByteArray()
            }
            side = minOf(side, maxOf(decoded.width, decoded.height)) * 3 / 4
        }
        return null
    }

    private fun write(context: Context, to: List<String>, subID: Int, threadID: String, body: PduBody): String {
        val row = MmsStore.insertOutgoing(context, to, subID, threadID, body)
        val id = "m$row"
        val token = UUID.randomUUID().toString()
        state(context).edit().putString("$row", token).commit()
        app = context.applicationContext
        try {
            val request = SendReq()
            // Plain digits: the composer marks only those as phone numbers, and a carrier refuses the rest.
            to.forEach { request.addTo(EncodedStringValue(if (SmsStore.isNumber(it)) PhoneNumberUtils.stripSeparators(it) else it)) }
            request.contentType = "application/vnd.wap.multipart.mixed".toByteArray()
            request.date = System.currentTimeMillis() / 1000
            request.body = body
            val name = "send-$row-$token.pdu"
            val dir = File(context.cacheDir, "mms-pdu").apply { mkdirs() }
            File(dir, name).writeBytes(PduComposer(context, request).make()!!)
            val done = PendingIntent.getBroadcast(
                context, 0,
                Intent(context, MmsSentReceiver::class.java).setData(Uri.parse("pigeon-mms-sent:$row/$token")),
                // The system fills the carrier's answer into it. Explicit, so only the extras can be filled in.
                if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0,
            )
            transport(MmsFileProvider.uri(context, name), done, subID)
        } catch (e: Exception) {
            // The row stays, as failed: the owner sees it and may send it again.
            Log.w(TAG, "a message was not handed over: ${e.javaClass.simpleName}")
            MmsStore.setSent(context, row, sent = false)
            forget(context, row)
            postSmsNotSent(context)
        }
        return id
    }

    /** Sends a failed message again, in place of the old one. */
    @Synchronized
    fun retry(context: Context, id: String): String {
        val row = MmsStore.rowOf(id)
        val failed = checkNotNull(MmsStore.failed(context, row)) { "There is no failed message to send again." }
        val body = PduBody()
        for (stored in MmsStore.parts(context, row)) {
            if (stored.type == "application/smil") continue
            val data = if (stored.type == "text/plain") stored.text.toByteArray() else MmsStore.bytes(context, stored.part)
            body.addPart(part(stored.type, stored.name.ifEmpty { "file" }, data))
        }
        val again = write(context, MmsStore.receivers(context, row), SmsSend.subFor(context, failed.thread), failed.thread, body)
        forget(context, row)
        MmsStore.delete(context, row)
        return again
    }

    /** Stops waiting for the answer on a message. */
    fun forget(context: Context, row: Long) {
        state(context).edit().remove("$row").commit()
        File(context.cacheDir, "mms-pdu").listFiles { f -> f.name.startsWith("send-$row-") }.orEmpty().forEach { it.delete() }
    }

    /** The system's answer to a send. [token] tells it from one for an earlier message under the same ID. */
    @Synchronized
    internal fun result(context: Context, row: Long, token: String, ok: Boolean, answer: ByteArray?) {
        if (state(context).getString("$row", null) != token) return
        // The system may have delivered the request while the carrier refused the message.
        val status = answer?.let { runCatching { PduParser(it, true).parse() }.getOrNull() as? SendConf }?.responseStatus
        val sent = ok && (status == null || status == PduHeaders.RESPONSE_STATUS_OK)
        MmsStore.setSent(context, row, sent)
        forget(context, row)
        if (!sent) postSmsNotSent(context)
        val thread = MmsStore.find(context, row)?.thread ?: return
        Engine.emit(SourceEvent("message", ChatKey(NetworkKind.SMS.id, thread), "m$row"))
    }

    private fun manager(context: Context, subID: Int): SmsManager {
        if (Build.VERSION.SDK_INT < 31) {
            @Suppress("DEPRECATION")
            return if (subID < 0) SmsManager.getDefault() else SmsManager.getSmsManagerForSubscriptionId(subID)
        }
        val manager = context.getSystemService(SmsManager::class.java)
        return if (subID < 0) manager else manager.createForSubscriptionId(subID)
    }
}

/** The system's answer to a send. Not exported. */
class MmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val (row, token) = intent.data?.schemeSpecificPart?.split('/')?.takeIf { it.size == 2 } ?: return
        val id = row.toLongOrNull() ?: return
        val ok = resultCode == Activity.RESULT_OK
        val answer = intent.getByteArrayExtra(SmsManager.EXTRA_MMS_DATA)
        val app = context.applicationContext
        val pending = goAsync()
        thread {
            try {
                MmsSend.result(app, id, token, ok, answer)
            } catch (e: Exception) {
                Log.w("MmsSentReceiver", "an answer was not stored: ${e.javaClass.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }
}
