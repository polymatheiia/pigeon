package dev.polymatheiia.pigeon

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.provider.Telephony
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import android.util.Log
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** A received text, or one part of a long one. [subID] is the SIM it came to, -1 when not said. */
data class Incoming(
    val address: String, val body: String, val sentMS: Long, val subID: Int,
    /** Kept with a message that is stored later than it came. */
    val receivedMS: Long = System.currentTimeMillis(),
)

/** Every read and write of the phone's message store. Blocks: never on the main thread. */
object SmsStore {
    /** Tests set it: the store takes nothing. */
    var failWrites = false

    /** The id ("s<row>") the message was stored under, or null when the store did not take it. */
    fun insertIncoming(context: Context, message: Incoming): String? {
        val values = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, message.address)
            put(Telephony.Sms.BODY, message.body)
            put(Telephony.Sms.DATE, message.receivedMS)
            put(Telephony.Sms.DATE_SENT, message.sentMS)
            put(Telephony.Sms.READ, 0)
            put(Telephony.Sms.SEEN, 0)
            put(Telephony.Sms.SUBSCRIPTION_ID, message.subID)
        }
        if (failWrites) return null
        return try {
            context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values)?.lastPathSegment?.let { "s$it" }
        } catch (e: Exception) {
            // Without the address or the text: they are the owner's.
            Log.w("SmsStore", "a received message was not stored: ${e.javaClass.simpleName}")
            null
        }
    }

    /** A sender with a name, as a bank may write under, is no number: nothing can be sent to it. */
    fun isNumber(address: String) = NUMBER.matches(address) && address.any { it.isDigit() }

    /** The store's thread with this number, made if there is none. */
    fun threadFor(context: Context, address: String) = Telephony.Threads.getOrCreateThreadId(context, address).toString()

    /** Threads the owner opened and has not yet written to: the store lists none without a message. */
    private val started = ConcurrentHashMap<String, Pair<String, Long>>()

    fun start(context: Context, address: String): String {
        require(isNumber(address)) { context.getString(R.string.sms_no_reply) }
        return threadFor(context, address).also { started[it] = address to System.currentTimeMillis() }
    }

    /** Who a thread is with, or "" when nobody is known. */
    fun addressOf(context: Context, threadID: String): String {
        var address = ""
        rows(context, "${Telephony.Sms.THREAD_ID} = ?", arrayOf(threadID)) { address = it.address; address.isEmpty() }
        return address.ifEmpty { started[threadID]?.first.orEmpty() }
    }

    fun insertOutgoing(context: Context, address: String, body: String, subID: Int): String {
        val values = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, address)
            put(Telephony.Sms.BODY, body)
            put(Telephony.Sms.DATE, System.currentTimeMillis())
            put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_OUTBOX)
            put(Telephony.Sms.READ, 1)
            put(Telephony.Sms.SEEN, 1)
            put(Telephony.Sms.SUBSCRIPTION_ID, subID)
        }
        val uri = context.contentResolver.insert(Telephony.Sms.CONTENT_URI, values)
        return "s" + checkNotNull(uri?.lastPathSegment) { "The message could not be saved." }
    }

    private fun uriOf(id: String) = ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, id.removePrefix("s").toLong())

    fun setSent(context: Context, id: String, sent: Boolean) {
        val type = if (sent) Telephony.Sms.MESSAGE_TYPE_SENT else Telephony.Sms.MESSAGE_TYPE_FAILED
        context.contentResolver.update(uriOf(id), ContentValues().apply { put(Telephony.Sms.TYPE, type) }, null, null)
    }

    /** The address and text of a message that reads as failed, or null. */
    fun failed(context: Context, id: String): Pair<String, String>? {
        var found: Pair<String, String>? = null
        rows(context, "${Telephony.Sms._ID} = ?", arrayOf(id.removePrefix("s"))) {
            if (status(it.type, it.atMS) == "failed") found = it.address to it.body
            false
        }
        return found
    }

    fun delete(context: Context, id: String) {
        context.contentResolver.delete(uriOf(id), null, null)
    }

    /** Removes the thread with everything in it, and returns the IDs its texts had. */
    fun deleteThread(context: Context, threadID: String): List<String> {
        val ids = mutableListOf<String>()
        rows(context, "${Telephony.Sms.THREAD_ID} = ?", arrayOf(threadID)) { ids += it.id; true }
        context.contentResolver.delete(ContentUris.withAppendedId(Telephony.Threads.CONTENT_URI, threadID.toLong()), null, null)
        started.remove(threadID)
        return ids
    }

    /** The SIM of the newest received message of the thread, or -1. */
    fun lastSub(context: Context, threadID: String): Int = context.contentResolver.query(
        Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.SUBSCRIPTION_ID),
        "${Telephony.Sms.THREAD_ID} = ? AND ${Telephony.Sms.TYPE} = ${Telephony.Sms.MESSAGE_TYPE_INBOX}",
        arrayOf(threadID), NEWEST_FIRST,
    )?.use { if (it.moveToFirst() && !it.isNull(0)) it.getInt(0) else -1 } ?: -1

    /** The thread the store put a message in. */
    fun threadOf(context: Context, id: String): String? = context.contentResolver.query(
        Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.THREAD_ID), "${Telephony.Sms._ID} = ?", arrayOf(id.removePrefix("s")), null,
    )?.use { if (it.moveToFirst()) it.getString(0) else null }

    private const val NETWORK = "sms"

    private val COLUMNS = arrayOf(
        Telephony.Sms._ID, Telephony.Sms.THREAD_ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY,
        Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.READ,
    )
    private const val NO_DRAFTS = "${Telephony.Sms.TYPE} != ${Telephony.Sms.MESSAGE_TYPE_DRAFT}"
    private const val NEWEST_FIRST = "${Telephony.Sms.DATE} DESC, ${Telephony.Sms._ID} DESC"
    private const val FOUND = 50
    /** A message still on its way after this long reads as failed: the app may have died before the answer. */
    private const val SEND_WAIT_MS = 10 * 60_000L

    /** What a number is made of. A sender with a name is not turned into one by the letters on a keypad. */
    private val NUMBER = Regex("\\+?[0-9 ().-]+")

    private class Row(val id: String, val thread: String, val address: String, val body: String, val atMS: Long, val type: Int, val read: Boolean) {
        val fromMe get() = type != Telephony.Sms.MESSAGE_TYPE_INBOX
    }

    /** The rows that match, newest first, until [take] says no more. */
    private fun rows(context: Context, selection: String, args: Array<String>, take: (Row) -> Boolean) {
        val cursor = context.contentResolver.query(
            Telephony.Sms.CONTENT_URI, COLUMNS, "$NO_DRAFTS AND ($selection)", args, NEWEST_FIRST,
        ) ?: throw IllegalStateException("The phone's messages could not be read.")
        cursor.use { while (it.moveToNext()) if (!take(row(it))) return }
    }

    private fun row(c: Cursor) = Row(
        "s" + c.getLong(0), c.getString(1).orEmpty(), c.getString(2).orEmpty(), c.getString(3).orEmpty(),
        c.getLong(4), c.getInt(5), c.getInt(6) != 0,
    )

    /** One chat for each thread of the store, newest first. */
    fun threads(context: Context): List<Chat> {
        val threads = LinkedHashMap<String, MutableList<Row>>()
        rows(context, "1", emptyArray()) { threads.getOrPut(it.thread) { mutableListOf() }.add(it) }
        val country = country(context)
        val unwritten = started.filterKeys { it !in threads }.map { (id, it) ->
            Chat(ChatKey(NETWORK, id), SmsContacts.name(context, it.first) ?: it.first, "", it.second, unread = false, phone = phone(it.first, country))
        }
        return unwritten + threads.map { (id, rows) ->
            val address = rows.firstOrNull { it.address.isNotEmpty() }?.address.orEmpty()
            Chat(
                ChatKey(NETWORK, id), SmsContacts.name(context, address) ?: address, rows.first().body, rows.first().atMS,
                unread = rows.any { !it.read && !it.fromMe },
                phone = phone(address, country),
                lastIncomingMS = rows.firstOrNull { !it.fromMe }?.atMS ?: 0,
            )
        }
    }

    /** The messages of a thread before the one with time [beforeMS] and ID [beforeID], oldest first. */
    fun page(context: Context, threadID: String, beforeMS: Long, beforeID: String, limit: Int = 50): List<Message> {
        var selection = "${Telephony.Sms.THREAD_ID} = ?"
        val args = mutableListOf(threadID)
        if (beforeID.isNotEmpty()) {
            selection += " AND (${Telephony.Sms.DATE} < ? OR (${Telephony.Sms.DATE} = ? AND ${Telephony.Sms._ID} < ?))"
            args += listOf(beforeMS.toString(), beforeMS.toString(), beforeID.removePrefix("s"))
        } else if (beforeMS != 0L) {
            selection += " AND ${Telephony.Sms.DATE} < ?"
            args += beforeMS.toString()
        }
        val page = mutableListOf<Message>()
        rows(context, selection, args.toTypedArray()) {
            page += message(it)
            page.size < limit
        }
        return page.asReversed()
    }

    private fun message(row: Row) = Message(
        row.id, if (row.fromMe) "" else row.address, row.body, status(row.type, row.atMS), row.atMS, row.fromMe,
        actions = Allowed(delete = true),
    )

    private fun status(type: Int, atMS: Long) = when (type) {
        Telephony.Sms.MESSAGE_TYPE_INBOX -> ""
        Telephony.Sms.MESSAGE_TYPE_SENT -> "sent"
        Telephony.Sms.MESSAGE_TYPE_FAILED -> "failed"
        else -> if (System.currentTimeMillis() - atMS > SEND_WAIT_MS) "failed" else "pending"
    }

    /** Chats by sender and messages by text. */
    fun search(context: Context, text: String): List<SearchHit> {
        val chats = threads(context)
        val named = chats.filter { it.name.contains(text, ignoreCase = true) }.map {
            SearchHit(it.key, it.name, false, "", it.preview, it.lastActivityMS, false)
        }
        val names = chats.associate { it.key.id to it.name }
        val like = "%" + text.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%"
        val found = mutableListOf<SearchHit>()
        rows(context, "${Telephony.Sms.BODY} LIKE ? ESCAPE '\\'", arrayOf(like)) {
            found += SearchHit(ChatKey(NETWORK, it.thread), names[it.thread].orEmpty(), false, it.id, it.body, it.atMS, it.fromMe)
            found.size < FOUND
        }
        return named + found
    }

    fun markRead(context: Context, threadID: String) {
        val selection = "${Telephony.Sms.THREAD_ID} = ? AND ${Telephony.Sms.READ} = 0"
        // An update that changes nothing still tells the observers, and they would ask again.
        var unread = false
        rows(context, selection, arrayOf(threadID)) { unread = true; false }
        if (!unread) return
        val values = ContentValues().apply {
            put(Telephony.Sms.READ, 1)
            put(Telephony.Sms.SEEN, 1)
        }
        context.contentResolver.update(Telephony.Sms.CONTENT_URI, values, selection, arrayOf(threadID))
    }

    private fun country(context: Context) =
        context.getSystemService(TelephonyManager::class.java)?.simCountryIso.orEmpty().ifEmpty { Locale.getDefault().country }.uppercase(Locale.ROOT)

    /** "+" and digits, or "" for a sender that is no whole number. */
    private fun phone(address: String, country: String) =
        if (NUMBER.matches(address)) PhoneNumberUtils.formatNumberToE164(address, country).orEmpty() else ""
}
