package dev.polymatheiia.pigeon

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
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
            // Without an address the store gives it no thread, and nothing could show it.
            if (message.address.isBlank()) {
                val unknown = context.getString(R.string.mms_unknown_sender)
                values.put(Telephony.Sms.ADDRESS, unknown)
                values.put(Telephony.Sms.THREAD_ID, threadFor(context, unknown).toLong())
            }
            idOf(context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values))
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

    /** The same for a group the owner made; who is in it is in the store. */
    private val startedGroups = ConcurrentHashMap<String, Long>()

    fun startGroup(context: Context, addresses: List<String>): String {
        require(addresses.all(::isNumber)) { context.getString(R.string.sms_no_reply) }
        return Telephony.Threads.getOrCreateThreadId(context, addresses.toSet()).toString()
            .also { startedGroups[it] = System.currentTimeMillis() }
    }

    fun start(context: Context, address: String): String {
        require(isNumber(address)) { context.getString(R.string.sms_no_reply) }
        return threadFor(context, address).also { started[it] = address to System.currentTimeMillis() }
    }

    /** Who a thread is with, or "" when nobody is known. */
    fun addressOf(context: Context, threadID: String): String {
        var address = ""
        rows(context, "${Telephony.Sms.THREAD_ID} = ?", arrayOf(threadID)) { address = it.address; address.isEmpty() }
        return address.ifEmpty { started[threadID]?.first.orEmpty() }.ifEmpty { members(context)[threadID]?.singleOrNull().orEmpty() }
    }

    fun isGroup(context: Context, threadID: String) = (members(context)[threadID]?.size ?: 0) > 1

    fun membersOf(context: Context, threadID: String) = members(context)[threadID].orEmpty()

    /** Who is in each thread, as the store has it. A group is known from this alone. */
    private fun members(context: Context): Map<String, List<String>> {
        val resolver = context.contentResolver
        val addresses = HashMap<String, String>()
        resolver.query(Uri.parse("content://mms-sms/canonical-addresses"), arrayOf("_id", "address"), null, null, null)?.use {
            while (it.moveToNext()) addresses[it.getString(0)] = it.getString(1).orEmpty()
        }
        val threads = HashMap<String, List<String>>()
        val simple = Telephony.Threads.CONTENT_URI.buildUpon().appendQueryParameter("simple", "true").build()
        resolver.query(simple, arrayOf("_id", "recipient_ids"), null, null, null)?.use {
            while (it.moveToNext()) {
                threads[it.getString(0)] = it.getString(1).orEmpty().split(' ').mapNotNull(addresses::get)
            }
        }
        return threads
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
        return checkNotNull(idOf(uri)) { "The message could not be saved." }
    }

    /** The id of an inserted message, or null when the store did not take it. */
    internal fun idOf(uri: Uri?): String? = uri?.lastPathSegment?.toLongOrNull()?.takeIf { it > 0 }?.let { "s$it" }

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
        if (MmsStore.isMms(id)) return MmsStore.delete(context, MmsStore.rowOf(id))
        context.contentResolver.delete(uriOf(id), null, null)
    }

    /** Removes the thread with everything in it, and returns the IDs its messages had. */
    fun deleteThread(context: Context, threadID: String): List<String> {
        val ids = mutableListOf<String>()
        rows(context, "${Telephony.Sms.THREAD_ID} = ?", arrayOf(threadID)) { ids += it.id; true }
        val pictures = mutableListOf<Long>()
        MmsStore.rows(context, "${Telephony.Mms.THREAD_ID} = ?", arrayOf(threadID)) { pictures += it.row; true }
        context.contentResolver.delete(ContentUris.withAppendedId(Telephony.Threads.CONTENT_URI, threadID.toLong()), null, null)
        pictures.forEach {
            MmsStore.forgetFiles(context, it)
            ids += "m$it"
        }
        started.remove(threadID)
        startedGroups.remove(threadID)
        return ids
    }

    /** When the newest received message of the thread came (0 for none), and to which SIM (-1 when not said). */
    fun lastReceived(context: Context, threadID: String): Pair<Long, Int> {
        var at = 0L
        var sub = -1
        context.contentResolver.query(
            Telephony.Sms.CONTENT_URI, arrayOf(Telephony.Sms.SUBSCRIPTION_ID, Telephony.Sms.DATE),
            "${Telephony.Sms.THREAD_ID} = ? AND ${Telephony.Sms.TYPE} = ${Telephony.Sms.MESSAGE_TYPE_INBOX}",
            arrayOf(threadID), NEWEST_FIRST,
        )?.use {
            if (it.moveToFirst()) {
                at = it.getLong(1)
                if (!it.isNull(0)) sub = it.getInt(0)
            }
        }
        MmsStore.rows(context, "${Telephony.Mms.THREAD_ID} = ? AND ${Telephony.Mms.MESSAGE_BOX} = ${Telephony.Mms.MESSAGE_BOX_INBOX}", arrayOf(threadID)) {
            if (it.atMS > at) {
                at = it.atMS
                sub = it.subID
            }
            false
        }
        return at to sub
    }

    /** The thread the store put a message in. */
    fun threadOf(context: Context, id: String): String? = if (MmsStore.isMms(id)) MmsStore.find(context, MmsStore.rowOf(id))?.thread else context.contentResolver.query(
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
    internal const val SEND_WAIT_MS = 10 * 60_000L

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

    /** What the list shows of a thread, gathered from both tables. */
    private class Summary {
        var address = ""
        var atMS = 0L
        var preview = ""
        var unread = false
        var lastIncomingMS = 0L
    }

    /** One chat for each thread of the store, newest first. */
    fun threads(context: Context): List<Chat> {
        val threads = LinkedHashMap<String, Summary>()
        rows(context, "1", emptyArray()) {
            val of = threads.getOrPut(it.thread) { Summary().apply { atMS = it.atMS; preview = it.body } }
            if (of.address.isEmpty()) of.address = it.address
            if (!it.read && !it.fromMe) of.unread = true
            if (!it.fromMe) of.lastIncomingMS = maxOf(of.lastIncomingMS, it.atMS)
            true
        }
        // The newest picture message of a thread, read further only where it is newer than every text.
        val newest = HashMap<String, MmsStore.Row>()
        MmsStore.rows(context, "1", emptyArray()) {
            val of = threads.getOrPut(it.thread) { Summary() }
            newest.putIfAbsent(it.thread, it)
            if (!it.read && !it.fromMe) of.unread = true
            if (!it.fromMe) of.lastIncomingMS = maxOf(of.lastIncomingMS, it.atMS)
            true
        }
        for ((id, row) in newest) {
            val of = threads.getValue(id)
            if (row.atMS < of.atMS) continue
            of.atMS = row.atMS
            of.preview = mmsMessages(context, row).first().body.ifEmpty { context.getString(R.string.mms_picture) }
        }
        val members = members(context)
        val country = country(context)
        fun named(address: String) = SmsContacts.name(context, address) ?: address
        val unwritten = started.filterKeys { it !in threads }.map { (id, it) ->
            Chat(ChatKey(NETWORK, id), named(it.first), "", it.second, unread = false, phone = phone(it.first, country))
        }
        val groups = startedGroups.filterKeys { it !in threads }.mapNotNull { (id, at) ->
            val of = members[id] ?: return@mapNotNull null
            Chat(ChatKey(NETWORK, id), of.joinToString(", ", transform = ::named), "", at, isGroup = true, unread = false)
        }
        return groups + unwritten + threads.entries.sortedByDescending { it.value.atMS }.map { (id, of) ->
            val group = members[id].orEmpty().takeIf { it.size > 1 }
            val address = of.address.ifEmpty { members[id]?.singleOrNull().orEmpty() }
            Chat(
                ChatKey(NETWORK, id), group?.joinToString(", ", transform = ::named) ?: named(address), of.preview, of.atMS,
                isGroup = group != null,
                unread = of.unread,
                phone = if (group != null) "" else phone(address, country),
                lastIncomingMS = of.lastIncomingMS,
            )
        }
    }

    /**
     * The messages of a thread before the one with time [beforeMS] and ID [beforeID], oldest first. The order is
     * time, then texts before picture messages, then the row. [limit] counts rows of the store.
     */
    fun page(context: Context, threadID: String, beforeMS: Long, beforeID: String, limit: Int = 50): List<Message> {
        val older = mutableListOf<Pair<Long, List<Message>>>()
        val beforeMms = MmsStore.isMms(beforeID)

        var selection = "${Telephony.Sms.THREAD_ID} = ?"
        val args = mutableListOf(threadID)
        if (beforeMms) {
            selection += " AND ${Telephony.Sms.DATE} <= ?"
            args += beforeMS.toString()
        } else if (beforeID.isNotEmpty()) {
            selection += " AND (${Telephony.Sms.DATE} < ? OR (${Telephony.Sms.DATE} = ? AND ${Telephony.Sms._ID} < ?))"
            args += listOf(beforeMS.toString(), beforeMS.toString(), beforeID.removePrefix("s"))
        } else if (beforeMS != 0L) {
            selection += " AND ${Telephony.Sms.DATE} < ?"
            args += beforeMS.toString()
        }
        var taken = 0
        rows(context, selection, args.toTypedArray()) {
            older += it.atMS to listOf(message(it))
            ++taken < limit
        }

        // Numbers are written into the text: a bound one is compared as a string.
        var pictures = "${Telephony.Mms.THREAD_ID} = ?"
        if (beforeMms) {
            val seconds = beforeMS / 1000
            pictures += " AND (date < $seconds OR (date = $seconds AND _id < ${MmsStore.rowOf(beforeID)}))"
        } else if (beforeMS != 0L) {
            pictures += " AND date <= ${(beforeMS - 1) / 1000}"
        }
        taken = 0
        val rows = mutableListOf<MmsStore.Row>()
        MmsStore.rows(context, pictures, arrayOf(threadID)) {
            rows += it
            ++taken < limit
        }
        rows.forEach { older += it.atMS to mmsMessages(context, it) }

        val inOrder = compareBy<Pair<Long, List<Message>>>({ it.first }, { MmsStore.isMms(it.second.first().id) })
            .thenBy { it.second.first().id.drop(1).toLong() }
        return older.sortedWith(inOrder).takeLast(limit).flatMap { it.second }
    }

    private fun mmsMessages(context: Context, row: MmsStore.Row) = MmsStore.messages(context, row) {
        when {
            it.waiting -> if (MmsReceive.downloading(it.row)) "pending" else "failed"
            !it.fromMe -> ""
            it.box == Telephony.Mms.MESSAGE_BOX_SENT -> "sent"
            it.box == Telephony.Mms.MESSAGE_BOX_FAILED -> "failed"
            else -> if (System.currentTimeMillis() - it.atMS > SEND_WAIT_MS) "failed" else "pending"
        }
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
        val words = LinkedHashMap<Long, String>()
        context.contentResolver.query(
            Uri.parse("content://mms/part"), arrayOf(Telephony.Mms.Part.MSG_ID, Telephony.Mms.Part.TEXT),
            "${Telephony.Mms.Part.CONTENT_TYPE} = 'text/plain' AND ${Telephony.Mms.Part.TEXT} LIKE ? ESCAPE '\\'",
            arrayOf(like), "${Telephony.Mms.Part.MSG_ID} DESC",
        )?.use { while (words.size < FOUND && it.moveToNext()) words.putIfAbsent(it.getLong(0), it.getString(1).orEmpty()) }
        for ((row, body) in words) {
            val of = MmsStore.find(context, row) ?: continue
            found += SearchHit(ChatKey(NETWORK, of.thread), names[of.thread].orEmpty(), false, of.id, body, of.atMS, of.fromMe)
        }
        return named + found.sortedByDescending { it.timestampMS }.take(FOUND)
    }

    fun markRead(context: Context, threadID: String) {
        val selection = "${Telephony.Sms.THREAD_ID} = ? AND ${Telephony.Sms.READ} = 0"
        // An update that changes nothing still tells the observers, and they would ask again.
        var unread = false
        MmsStore.markRead(context, threadID)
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
