package dev.polymatheiia.pigeon

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.provider.Telephony
import dev.polymatheiia.pigeon.mms.pdu.CharacterSets
import dev.polymatheiia.pigeon.mms.pdu.EncodedStringValue
import dev.polymatheiia.pigeon.mms.pdu.PduBody
import dev.polymatheiia.pigeon.mms.pdu.PduHeaders
import dev.polymatheiia.pigeon.mms.pdu.RetrieveConf
import java.io.File

/** The picture messages of the phone's store. Blocks: never on the main thread. A message's ID is "m<row>". */
internal object MmsStore {
    /** [type] is the PDU's: a notification is a message not yet downloaded. */
    class Row(
        val row: Long, val thread: String, val atMS: Long, val box: Int, val type: Int, val read: Boolean,
        val subject: String, val subjectCharset: Int, val subID: Int, val transaction: String, val url: String,
    ) {
        val id get() = "m$row"
        val fromMe get() = box != Telephony.Mms.MESSAGE_BOX_INBOX
        val waiting get() = type == PduHeaders.MESSAGE_TYPE_NOTIFICATION_IND
    }

    /** One file or text of a message. */
    class Part(val part: Long, val type: String, val name: String, val text: String)

    private const val SIM = "sub_id"
    private const val CACHE = "sms-parts"
    private const val NAME_BYTES = 200

    /** Messages, not delivery or read reports, and no drafts. */
    private val MESSAGES = "${Telephony.Mms.MESSAGE_TYPE} IN (${PduHeaders.MESSAGE_TYPE_SEND_REQ}, " +
        "${PduHeaders.MESSAGE_TYPE_NOTIFICATION_IND}, ${PduHeaders.MESSAGE_TYPE_RETRIEVE_CONF}) " +
        "AND ${Telephony.Mms.MESSAGE_BOX} != ${Telephony.Mms.MESSAGE_BOX_DRAFTS}"

    const val NEWEST_FIRST = "date DESC, _id DESC"

    private val COLUMNS = arrayOf(
        Telephony.Mms._ID, Telephony.Mms.THREAD_ID, Telephony.Mms.DATE, Telephony.Mms.MESSAGE_BOX, Telephony.Mms.MESSAGE_TYPE,
        Telephony.Mms.READ, Telephony.Mms.SUBJECT, Telephony.Mms.SUBJECT_CHARSET, SIM, Telephony.Mms.TRANSACTION_ID,
        Telephony.Mms.CONTENT_LOCATION,
    )

    fun isMms(id: String) = id.startsWith("m")

    fun rowOf(id: String): Long = id.drop(1).substringBefore('.').toLong()

    private fun uri(row: Long) = ContentUris.withAppendedId(Telephony.Mms.CONTENT_URI, row)

    /** The rows that match, newest first, until [take] says no more. */
    fun rows(context: Context, selection: String, args: Array<String>, take: (Row) -> Boolean) {
        val cursor = context.contentResolver.query(
            Telephony.Mms.CONTENT_URI, COLUMNS, "$MESSAGES AND ($selection)", args, NEWEST_FIRST,
        ) ?: throw IllegalStateException("The phone's messages could not be read.")
        cursor.use { while (it.moveToNext()) if (!take(row(it))) return }
    }

    private fun row(c: Cursor) = Row(
        c.getLong(0), c.getString(1).orEmpty(), c.getLong(2) * 1000, c.getInt(3), c.getInt(4), c.getInt(5) != 0,
        c.getString(6).orEmpty(), c.getInt(7), if (c.isNull(8)) -1 else c.getInt(8), c.getString(9).orEmpty(), c.getString(10).orEmpty(),
    )

    fun find(context: Context, row: Long): Row? {
        var found: Row? = null
        rows(context, "${Telephony.Mms._ID} = ?", arrayOf(row.toString())) { found = it; false }
        return found
    }

    fun hasIncoming(context: Context, threadID: String): Boolean {
        var found = false
        val selection = "${Telephony.Mms.THREAD_ID} = ? AND ${Telephony.Mms.MESSAGE_BOX} = ${Telephony.Mms.MESSAGE_BOX_INBOX}"
        rows(context, selection, arrayOf(threadID)) { found = true; false }
        return found
    }

    fun findNotice(context: Context, transaction: String, url: String): Row? {
        var found: Row? = null
        rows(context, "${Telephony.Mms.TRANSACTION_ID} = ? AND ${Telephony.Mms.CONTENT_LOCATION} = ?", arrayOf(transaction, url)) {
            found = it
            false
        }
        return found
    }

    /** The store keeps header texts as one byte per byte, with their character set beside them. */
    private fun decoded(text: String, charset: Int) =
        if (text.isEmpty() || charset == 0) text else EncodedStringValue(charset, text.toByteArray(Charsets.ISO_8859_1)).string

    fun parts(context: Context, row: Long): List<Part> {
        val found = mutableListOf<Part>()
        context.contentResolver.query(
            Uri.parse("content://mms/$row/part"),
            arrayOf(Telephony.Mms.Part._ID, Telephony.Mms.Part.CONTENT_TYPE, Telephony.Mms.Part.CONTENT_LOCATION, Telephony.Mms.Part.TEXT),
            null, null, "${Telephony.Mms.Part.SEQ}, ${Telephony.Mms.Part._ID}",
        )?.use {
            while (it.moveToNext()) found += Part(it.getLong(0), it.getString(1).orEmpty(), shortName(it.getString(2).orEmpty()), it.getString(3).orEmpty())
        }
        return found
    }

    /** A sender may give a file a name longer than the phone takes. Cut between characters, the ending kept. */
    private fun shortName(name: String): String {
        if (name.toByteArray().size <= NAME_BYTES) return name
        val dot = name.lastIndexOf('.')
        val ending = if (dot >= 0 && name.length - dot <= 16) name.substring(dot) else ""
        val stem = StringBuilder()
        var left = NAME_BYTES - ending.toByteArray().size
        var at = 0
        while (at < name.length - ending.length) {
            val character = String(Character.toChars(name.codePointAt(at)))
            left -= character.toByteArray().size
            if (left < 0) break
            stem.append(character)
            at += character.length
        }
        return "$stem$ending"
    }

    /** The files of a message: everything but its words and the layout that goes with them. */
    fun files(parts: List<Part>) = parts.filter { it.type != "text/plain" && it.type != "application/smil" }

    fun words(row: Row, parts: List<Part>): String =
        (listOf(decoded(row.subject, row.subjectCharset)) + parts.filter { it.type == "text/plain" }.map { it.text })
            .filter { it.isNotBlank() }.joinToString("\n")

    fun sender(context: Context, row: Long): String = context.contentResolver.query(
        Uri.parse("content://mms/$row/addr"), arrayOf(Telephony.Mms.Addr.ADDRESS, Telephony.Mms.Addr.CHARSET),
        "${Telephony.Mms.Addr.TYPE} = ${PduHeaders.FROM}", null, null,
    )?.use { if (it.moveToFirst()) decoded(it.getString(0).orEmpty(), it.getInt(1)) else null }.orEmpty()

    private fun addAddress(context: Context, row: Long, address: String, type: Int) {
        val values = ContentValues().apply {
            put(Telephony.Mms.Addr.ADDRESS, address)
            put(Telephony.Mms.Addr.TYPE, type)
            put(Telephony.Mms.Addr.CHARSET, CharacterSets.UTF_8)
        }
        context.contentResolver.insert(Uri.parse("content://mms/$row/addr"), values)
    }

    /** The entry that stands for a message until it is downloaded. */
    fun insertWaiting(context: Context, from: String, transaction: String, url: String, subID: Int, threadID: String): Long {
        val values = ContentValues().apply {
            put(Telephony.Mms.THREAD_ID, threadID.toLong())
            put(Telephony.Mms.DATE, System.currentTimeMillis() / 1000)
            put(Telephony.Mms.MESSAGE_BOX, Telephony.Mms.MESSAGE_BOX_INBOX)
            put(Telephony.Mms.MESSAGE_TYPE, PduHeaders.MESSAGE_TYPE_NOTIFICATION_IND)
            put(Telephony.Mms.MMS_VERSION, PduHeaders.CURRENT_MMS_VERSION)
            put(Telephony.Mms.TRANSACTION_ID, transaction)
            put(Telephony.Mms.CONTENT_LOCATION, url)
            put(Telephony.Mms.READ, 0)
            put(Telephony.Mms.SEEN, 0)
            put(SIM, subID)
        }
        check(!SmsStore.failWrites) { "not stored" }
        val inserted = context.contentResolver.insert(Telephony.Mms.Inbox.CONTENT_URI, values)
        val row = checkNotNull(inserted?.lastPathSegment?.toLongOrNull()?.takeIf { it > 0 }) { "not stored" }
        addAddress(context, row, from, PduHeaders.FROM)
        return row
    }

    /** Writes what was downloaded into the waiting entry. It stays waiting until everything is there. */
    fun complete(context: Context, row: Long, conf: RetrieveConf, threadID: String, from: String, to: List<String>, cc: List<String>) {
        check(!SmsStore.failWrites) { "not stored" }
        val resolver = context.contentResolver
        val parts = Uri.parse("content://mms/$row/part")
        // Left by an attempt that did not finish.
        resolver.delete(parts, null, null)
        resolver.delete(Uri.parse("content://mms/$row/addr"), null, null)
        addAddress(context, row, from, PduHeaders.FROM)
        to.forEach { addAddress(context, row, it, PduHeaders.TO) }
        cc.forEach { addAddress(context, row, it, PduHeaders.CC) }
        addParts(context, row, conf.body)
        val values = ContentValues().apply {
            put(Telephony.Mms.THREAD_ID, threadID.toLong())
            put(Telephony.Mms.MESSAGE_TYPE, PduHeaders.MESSAGE_TYPE_RETRIEVE_CONF)
            put(Telephony.Mms.CONTENT_TYPE, "application/vnd.wap.multipart.related")
            // What was read, if anything, was the line that said it was downloading.
            put(Telephony.Mms.READ, 0)
            put(Telephony.Mms.SEEN, 0)
            conf.subject?.let {
                put(Telephony.Mms.SUBJECT, String(it.textString, Charsets.ISO_8859_1))
                put(Telephony.Mms.SUBJECT_CHARSET, it.characterSet)
            }
        }
        check(resolver.update(uri(row), values, null, null) == 1) { "not stored" }
    }

    private fun addParts(context: Context, row: Long, body: PduBody?) {
        val resolver = context.contentResolver
        val parts = Uri.parse("content://mms/$row/part")
        for (i in 0 until (body?.partsNum ?: 0)) {
            val part = body!!.getPart(i)
            val type = part.contentType?.let { String(it, Charsets.ISO_8859_1) }?.lowercase() ?: "application/octet-stream"
            // The store names its file after this one.
            val name = shortName((part.contentLocation ?: part.name ?: part.filename)?.let { String(it, Charsets.UTF_8) }.orEmpty())
            val data = part.data ?: ByteArray(0)
            val inline = type == "text/plain" || type == "application/smil"
            val charset = part.charset.takeIf { it != 0 } ?: CharacterSets.UTF_8
            val values = ContentValues().apply {
                put(Telephony.Mms.Part.SEQ, if (type == "application/smil") -1 else i)
                put(Telephony.Mms.Part.CONTENT_TYPE, type)
                put(Telephony.Mms.Part.CONTENT_LOCATION, name)
                part.contentId?.let { put(Telephony.Mms.Part.CONTENT_ID, String(it, Charsets.ISO_8859_1)) }
                if (inline) {
                    put(Telephony.Mms.Part.CHARSET, charset)
                    put(Telephony.Mms.Part.TEXT, EncodedStringValue(charset, data).string)
                }
            }
            val stored = checkNotNull(resolver.insert(parts, values)) { "not stored" }
            if (!inline) resolver.openOutputStream(stored)!!.use { it.write(data) }
        }
    }

    /** A message going out, waiting for the system's answer. */
    fun insertOutgoing(context: Context, to: List<String>, subID: Int, threadID: String, body: PduBody): Long {
        val values = ContentValues().apply {
            put(Telephony.Mms.THREAD_ID, threadID.toLong())
            put(Telephony.Mms.DATE, System.currentTimeMillis() / 1000)
            put(Telephony.Mms.MESSAGE_BOX, Telephony.Mms.MESSAGE_BOX_OUTBOX)
            put(Telephony.Mms.MESSAGE_TYPE, PduHeaders.MESSAGE_TYPE_SEND_REQ)
            put(Telephony.Mms.MMS_VERSION, PduHeaders.CURRENT_MMS_VERSION)
            put(Telephony.Mms.CONTENT_TYPE, "application/vnd.wap.multipart.mixed")
            put(Telephony.Mms.READ, 1)
            put(Telephony.Mms.SEEN, 1)
            put(SIM, subID)
        }
        check(!SmsStore.failWrites) { "The message could not be saved." }
        val inserted = context.contentResolver.insert(Telephony.Mms.Outbox.CONTENT_URI, values)
        val row = checkNotNull(inserted?.lastPathSegment?.toLongOrNull()?.takeIf { it > 0 }) { "The message could not be saved." }
        try {
            to.forEach { addAddress(context, row, it, PduHeaders.TO) }
            addParts(context, row, body)
        } catch (e: Exception) {
            // Half a message would be shown as one that waits to go.
            delete(context, row)
            throw e
        }
        return row
    }

    fun setSent(context: Context, row: Long, sent: Boolean) {
        val box = if (sent) Telephony.Mms.MESSAGE_BOX_SENT else Telephony.Mms.MESSAGE_BOX_FAILED
        context.contentResolver.update(uri(row), ContentValues().apply { put(Telephony.Mms.MESSAGE_BOX, box) }, null, null)
    }

    /** The entry of an outgoing message that reads as failed, or null. */
    fun failed(context: Context, row: Long): Row? = find(context, row)?.takeIf {
        it.fromMe && !it.waiting && (it.box == Telephony.Mms.MESSAGE_BOX_FAILED || System.currentTimeMillis() - it.atMS > SmsStore.SEND_WAIT_MS)
    }

    fun receivers(context: Context, row: Long): List<String> {
        val found = mutableListOf<String>()
        context.contentResolver.query(
            Uri.parse("content://mms/$row/addr"), arrayOf(Telephony.Mms.Addr.ADDRESS, Telephony.Mms.Addr.CHARSET),
            "${Telephony.Mms.Addr.TYPE} = ${PduHeaders.TO}", null, null,
        )?.use { while (it.moveToNext()) found += decoded(it.getString(0).orEmpty(), it.getInt(1)) }
        return found
    }

    fun bytes(context: Context, part: Long): ByteArray =
        context.contentResolver.openInputStream(Uri.parse("content://mms/part/$part"))!!.use { it.readBytes() }

    fun markRead(context: Context, threadID: String) {
        val selection = "${Telephony.Mms.THREAD_ID} = ? AND ${Telephony.Mms.READ} = 0"
        var unread = false
        rows(context, selection, arrayOf(threadID)) { unread = true; false }
        if (!unread) return
        val values = ContentValues().apply {
            put(Telephony.Mms.READ, 1)
            put(Telephony.Mms.SEEN, 1)
        }
        context.contentResolver.update(Telephony.Mms.CONTENT_URI, values, selection, arrayOf(threadID))
    }

    fun delete(context: Context, row: Long) {
        context.contentResolver.delete(uri(row), null, null)
        forgetFiles(context, row)
    }

    fun forgetFiles(context: Context, row: Long) {
        File(context.cacheDir, CACHE).listFiles { f -> f.name.startsWith("$row-") }.orEmpty().forEach { it.delete() }
    }

    /** Where a part's sealed copy is. The time is in the name: the store gives a deleted row's ID out again. */
    private fun sealed(context: Context, row: Row, part: Long) =
        File(File(context.cacheDir, CACHE), "${row.row}-$part-${row.atMS}${Vault.SUFFIX}")

    /** The sealed copy of a message's file, made if need be. */
    fun fetch(context: Context, id: String): String {
        val row = checkNotNull(find(context, rowOf(id))) { "This message is gone." }
        val files = files(parts(context, row.row))
        val named = id.substringAfter('.', "").toLongOrNull()
        val part = checkNotNull(if (named == null) files.firstOrNull() else files.firstOrNull { it.part == named }) { "This message has no file." }
        val file = sealed(context, row, part.part)
        if (!file.isFile) {
            file.parentFile!!.mkdirs()
            // Written whole or not at all.
            context.contentResolver.openInputStream(Uri.parse("content://mms/part/${part.part}"))!!.use { from ->
                Vault.write(context, file) { from.copyTo(it) }
            }
        }
        return file.path
    }

    private fun kind(type: String) = when {
        type.startsWith("image/") -> MediaKind.PHOTO
        type.startsWith("video/") -> MediaKind.VIDEO
        type.startsWith("audio/") -> MediaKind.AUDIO
        else -> MediaKind.FILE
    }

    /** One message of the thread for a row, and one more for each file past the first. */
    fun messages(context: Context, row: Row, status: (Row) -> String): List<Message> {
        val sender = if (row.fromMe) "" else sender(context, row.row)
        fun message(id: String, body: String, media: Media?) =
            Message(id, sender, body, status(row), row.atMS, row.fromMe, media = media, actions = Allowed(delete = true))
        if (row.waiting) {
            val words = if (status(row) == "failed") R.string.mms_not_downloaded else R.string.mms_downloading
            return listOf(message(row.id, context.getString(words), null))
        }
        val parts = parts(context, row.row)
        val words = words(row, parts)
        val media = files(parts).map {
            val cached = sealed(context, row, it.part)
            it.part to Media(kind(it.type), it.name, it.type, 0, if (cached.isFile) cached.path else "")
        }
        val first = message(row.id, words, media.firstOrNull()?.second)
        return listOf(first) + media.drop(1).map { (part, file) -> message("${row.id}.$part", "", file) }
    }
}
