package dev.polymatheiia.pigeon

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.provider.Telephony
import android.telephony.PhoneNumberUtils
import android.telephony.TelephonyManager
import android.util.Log
import java.util.Locale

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
        return threads.map { (id, rows) ->
            val address = rows.firstOrNull { it.address.isNotEmpty() }?.address.orEmpty()
            Chat(
                ChatKey(NETWORK, id), address, rows.first().body, rows.first().atMS,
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
        row.id, if (row.fromMe) "" else row.address, row.body, status(row.type), row.atMS, row.fromMe,
    )

    private fun status(type: Int) = when (type) {
        Telephony.Sms.MESSAGE_TYPE_INBOX -> ""
        Telephony.Sms.MESSAGE_TYPE_SENT -> "sent"
        Telephony.Sms.MESSAGE_TYPE_FAILED -> "failed"
        else -> "pending"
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
