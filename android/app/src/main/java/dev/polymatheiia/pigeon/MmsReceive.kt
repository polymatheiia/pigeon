package dev.polymatheiia.pigeon

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.Telephony
import android.telephony.PhoneNumberUtils
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import android.util.Log
import dev.polymatheiia.pigeon.mms.pdu.AcknowledgeInd
import dev.polymatheiia.pigeon.mms.pdu.EncodedStringValue
import dev.polymatheiia.pigeon.mms.pdu.GenericPdu
import dev.polymatheiia.pigeon.mms.pdu.NotificationInd
import dev.polymatheiia.pigeon.mms.pdu.NotifyRespInd
import dev.polymatheiia.pigeon.mms.pdu.PduComposer
import dev.polymatheiia.pigeon.mms.pdu.PduHeaders
import dev.polymatheiia.pigeon.mms.pdu.PduParser
import dev.polymatheiia.pigeon.mms.pdu.RetrieveConf
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/**
 * A picture message comes as a short notice; the message itself is downloaded through the system. The notice is
 * kept as a file until the store has an entry for it. It needs no engine, vault or app lock.
 */
object MmsReceive {
    private const val WAITING = "mms-waiting"
    private const val BROKEN = "mms-broken"
    private const val PDUS = "mms-pdu"
    private const val KEPT_BROKEN = 20
    private const val MAX_RECEIVERS = 100
    private const val STALE_MS = 24 * 60 * 60_000L
    private const val TAG = "MmsReceive"

    /** The application's, for the download, set before one is asked for. */
    private lateinit var app: Context

    /** Tests replace these three: there is no carrier on an emulator. */
    var download: (url: String, into: Uri, done: PendingIntent, subID: Int) -> Unit = { url, into, done, subID ->
        manager(app, subID).downloadMultimediaMessage(app, url, into, null, done)
    }
    var acknowledge: (context: Context, pdu: Uri, subID: Int) -> Unit = { context, pdu, subID ->
        manager(context, subID).sendMultimediaMessage(context, pdu, null, null, null)
    }
    var ownNumbers: (context: Context, subID: Int) -> List<String> = ::simNumbers

    /** The downloads this process waits for. A row that waits and is not here has no answer coming. */
    private val inFlight = ConcurrentHashMap.newKeySet<Long>()

    fun downloading(row: Long) = row in inFlight

    fun forgetDownloads() = inFlight.clear()

    private fun state(context: Context) = context.getSharedPreferences("mms", Context.MODE_PRIVATE)

    fun forget(context: Context, row: Long) {
        inFlight.remove(row)
        state(context).edit().remove("$row:token").remove("$row:told").remove("$row:answered").remove("$row:manual").commit()
    }

    fun delete(context: Context, id: String) {
        val row = MmsStore.rowOf(id)
        forget(context, row)
        MmsStore.delete(context, row)
    }

    /** True once the system has answered the newest download of the message. */
    fun answered(context: Context, id: String) = state(context).getBoolean("${MmsStore.rowOf(id)}:answered", false)

    /** The notice as it came, on disk before anything is made of it. */
    fun keep(context: Context, push: ByteArray, subID: Int): File {
        val dir = File(context.filesDir, WAITING).apply { mkdirs() }
        val half = File.createTempFile("mms", ".tmp", dir)
        half.writeBytes(push)
        val file = File(dir, "${UUID.randomUUID()}_$subID.pdu")
        check(half.renameTo(file)) { "not renamed" }
        return file
    }

    /** A notice as the system delivers it. */
    internal fun arrived(context: Context, push: ByteArray, subID: Int) {
        val file = try {
            keep(context, push, subID)
        } catch (e: Exception) {
            // A full disk: the notice is lost, so the owner is told while there is something to do about it.
            Log.w(TAG, "a notice was not kept: ${e.javaClass.simpleName}")
            postSmsNotSaved(context)
            return
        }
        take(context, file)
    }

    /** Makes an entry of a kept notice. A notice the store did not take stays for the next start. */
    fun take(context: Context, file: File) {
        val due = synchronized(this) {
            if (!file.isFile) return
            val subID = file.name.removeSuffix(".pdu").substringAfter('_', "-1").toIntOrNull() ?: -1
            runCatching { store(context, file.readBytes(), subID) }
                .onSuccess { file.delete() }
                .onFailure {
                    Log.w(TAG, "a notice was not stored: ${it.javaClass.simpleName}")
                    postSmsNotSaved(context)
                }
                .getOrNull()?.second
        }
        due?.let { tell(context, it) }
    }

    /** What was kept and never made an entry, at start. */
    fun processWaiting(context: Context) {
        if (!SmsRole.held(context)) return
        File(context.filesDir, WAITING).listFiles { f -> f.name.endsWith(".pdu") }.orEmpty().forEach { take(context, it) }
        restartCutOff(context)
        File(context.cacheDir, PDUS).listFiles { f -> f.lastModified() < System.currentTimeMillis() - STALE_MS }
            .orEmpty().forEach { it.delete() }
    }

    /** A download that was asked for and never answered, and about which nothing was said: a restart cut it off. */
    private fun restartCutOff(context: Context) {
        val due = synchronized(this) {
            val asked = state(context).all.keys.filter { it.endsWith(":token") }.mapNotNull { it.removeSuffix(":token").toLongOrNull() }
            asked.filter { !downloading(it) && !state(context).getBoolean("$it:told", false) }
                .mapNotNull { start(context, "m$it") }
        }
        due.forEach { tell(context, it) }
    }

    private fun parse(pdu: ByteArray): GenericPdu? = runCatching { PduParser(pdu, true).parse() }.getOrNull()

    /** Kept sealed, as it holds the words and pictures of a message; the newest [KEPT_BROKEN] only. */
    private fun keepBroken(context: Context, pdu: ByteArray) {
        val dir = File(context.filesDir, BROKEN).apply { mkdirs() }
        runCatching {
            val file = File(dir, "${System.currentTimeMillis()}-${UUID.randomUUID()}.pdu${Vault.SUFFIX}")
            Vault.write(context, file) { it.write(pdu) }
        }.onFailure { Log.w(TAG, "an unreadable message was not kept: ${it.javaClass.simpleName}") }
        dir.listFiles().orEmpty().sortedByDescending { it.name }.drop(KEPT_BROKEN).forEach { it.delete() }
    }

    private fun number(value: EncodedStringValue?) = value?.string.orEmpty().substringBefore("/TYPE=")
        // What stands for a sender who withholds the number.
        .takeIf { it != PduHeaders.FROM_INSERT_ADDRESS_TOKEN_STR }.orEmpty()

    /**
     * Stores the entry of a new notice and asks for the message. Returns its ID, the same for a repeated notice,
     * or "" for what is no notice. Never on the main thread.
     */
    fun notice(context: Context, push: ByteArray, subID: Int): String {
        val (id, due) = synchronized(this) { store(context, push, subID) }
        due?.let { tell(context, it) }
        return id
    }

    /** The work of [notice], for a caller that holds the lock and does the telling after it. */
    private fun store(context: Context, push: ByteArray, subID: Int): Pair<String, Due?> {
        val pdu = parse(push)
        if (pdu !is NotificationInd) {
            // A delivery or read report is nothing to keep.
            if (pdu == null) {
                keepBroken(context, push)
                postSmsNotSaved(context)
            }
            return "" to null
        }
        val transaction = String(pdu.transactionId, Charsets.ISO_8859_1)
        val url = String(pdu.contentLocation, Charsets.ISO_8859_1)
        MmsStore.findNotice(context, transaction, url)?.let {
            return it.id to if (it.waiting && !downloading(it.row)) start(context, it.id) else null
        }
        val from = number(pdu.from).ifEmpty { context.getString(R.string.mms_unknown_sender) }
        val row = MmsStore.insertWaiting(context, from, transaction, url, subID, SmsStore.threadFor(context, from))
        forget(context, row)
        return "m$row" to start(context, "m$row")
    }

    /** Asks the system for the message of a waiting entry. Returns what there is to say if it did not start. */
    private fun start(context: Context, id: String): Due? {
        val row = MmsStore.find(context, MmsStore.rowOf(id))?.takeIf { it.waiting } ?: return null
        val token = UUID.randomUUID().toString()
        state(context).edit().putString("${row.row}:token", token).remove("${row.row}:answered").commit()
        inFlight.add(row.row)
        app = context.applicationContext
        try {
            File(context.cacheDir, PDUS).mkdirs()
            val done = PendingIntent.getBroadcast(
                context, 0,
                Intent(context, MmsDownloadedReceiver::class.java).setData(Uri.parse("pigeon-mms:${row.row}/$token")),
                PendingIntent.FLAG_IMMUTABLE,
            )
            // Some carriers want the transaction on the end of the address.
            val url = if (row.url.endsWith("=") && appendsTransaction(context, row.subID)) row.url + row.transaction else row.url
            download(url, MmsFileProvider.uri(context, "${row.row}-$token.pdu"), done, row.subID)
        } catch (e: Exception) {
            Log.w(TAG, "a download did not start: ${e.javaClass.simpleName}")
            return fail(context, id)
        }
        return null
    }

    fun retry(context: Context, id: String): String {
        val row = checkNotNull(MmsStore.find(context, MmsStore.rowOf(id))?.takeIf { it.waiting }) { "There is nothing to download." }
        if (!downloading(row.row)) {
            state(context).edit().putBoolean("${row.row}:manual", true).commit()
            synchronized(this) { start(context, row.id) }?.let { tell(context, it) }
            changed(row.thread, row.id)
        }
        return id
    }

    /** The system's answer to a download. [token] tells it from one for an earlier message under the same ID. */
    internal fun result(context: Context, row: Long, token: String, ok: Boolean) {
        if (state(context).getString("$row:token", null) != token) return
        state(context).edit().putBoolean("$row:answered", true).commit()
        val file = File(File(context.cacheDir, PDUS), "$row-$token.pdu")
        if (ok && file.length() > 0) {
            runCatching { downloaded(context, "m$row", file.readBytes()) }.onFailure {
                Log.w(TAG, "a downloaded message was not stored: ${it.javaClass.simpleName}")
                failed(context, "m$row")
            }
        } else {
            failed(context, "m$row")
        }
        file.delete()
    }

    fun failed(context: Context, id: String) {
        synchronized(this) { fail(context, id) }?.let { tell(context, it) }
    }

    private fun fail(context: Context, id: String): Due? {
        val row = MmsStore.find(context, MmsStore.rowOf(id)) ?: return null
        inFlight.remove(row.row)
        return if (row.waiting) Due(row.row, row.thread) else null
    }

    /** Writes a downloaded message into its entry. Never on the main thread. */
    fun downloaded(context: Context, id: String, pdu: ByteArray) {
        synchronized(this) { write(context, id, pdu) }?.let { tell(context, it) }
    }

    private fun write(context: Context, id: String, pdu: ByteArray): Due? {
        val row = MmsStore.find(context, MmsStore.rowOf(id))?.takeIf { it.waiting } ?: return null
        val conf = parse(pdu) as? RetrieveConf
        if (conf == null) {
            keepBroken(context, pdu)
            return fail(context, id)
        }
        // An answer without a status is the message.
        if (conf.retrieveStatus != 0 && conf.retrieveStatus != PduHeaders.RETRIEVE_STATUS_OK) return fail(context, id)
        val from = number(conf.from).ifEmpty { MmsStore.sender(context, row.row) }
        val to = conf.to.orEmpty().map(::number)
        val cc = conf.cc.orEmpty().map(::number)
        // Refused whole: a list cut short would be another group, and a reply would miss people.
        if (to.size + cc.size > MAX_RECEIVERS) {
            keepBroken(context, pdu)
            return fail(context, id)
        }
        val thread = threadFor(context, from, to + cc, row.subID)
        MmsStore.complete(context, row.row, conf, thread, from, to, cc)
        inFlight.remove(row.row)
        confirm(context, row)
        return Due(row.row, thread)
    }

    /** One other receiver is the owner; with more it is a group, of everyone but the owner. */
    private fun threadFor(context: Context, from: String, receivers: List<String>, subID: Int): String {
        if (receivers.size <= 1) return SmsStore.threadFor(context, from)
        val own = ownNumbers(context, subID)
        val members = linkedSetOf(from)
        for (address in receivers) {
            if (own.none { same(it, address) } && members.none { same(it, address) }) members += address
        }
        return Telephony.Threads.getOrCreateThreadId(context, members).toString()
    }

    @Suppress("DEPRECATION")
    internal fun same(a: String, b: String) = PhoneNumberUtils.compare(a, b)

    /** Tells the carrier that it arrived, or it may announce it again. Failure costs no more than that. */
    private fun confirm(context: Context, row: MmsStore.Row) {
        runCatching {
            val transaction = row.transaction.toByteArray(Charsets.ISO_8859_1)
            val pdu = if (state(context).getBoolean("${row.row}:manual", false)) {
                AcknowledgeInd(PduHeaders.CURRENT_MMS_VERSION, transaction)
            } else {
                NotifyRespInd(PduHeaders.CURRENT_MMS_VERSION, transaction, PduHeaders.STATUS_RETRIEVED)
            }
            val name = "ack-${row.row}.pdu"
            File(File(context.cacheDir, PDUS).apply { mkdirs() }, name).writeBytes(PduComposer(context, pdu).make()!!)
            acknowledge(context, MmsFileProvider.uri(context, name), row.subID)
        }.onFailure { Log.w(TAG, "a download was not acknowledged: ${it.javaClass.simpleName}") }
        state(context).edit().remove("${row.row}:manual").commit()
    }

    /** A message there is something to say about. */
    private class Due(val row: Long, val thread: String)

    /**
     * A notification, once for each message; after that only the screens are told. Not to be called with the lock
     * held: it may wait for the engine.
     */
    private fun tell(context: Context, due: Due) {
        val told = synchronized(this) {
            state(context).getBoolean("${due.row}:told", false)
                .also { if (!it) state(context).edit().putBoolean("${due.row}:told", true).commit() }
        }
        if (told) changed(due.thread, "m${due.row}") else SmsReceive.announce(context, "m${due.row}")
    }

    private fun changed(thread: String, id: String) {
        Engine.emit(SourceEvent("message", ChatKey(NetworkKind.SMS.id, thread), id))
    }

    private fun manager(context: Context, subID: Int): SmsManager {
        if (Build.VERSION.SDK_INT < 31) {
            @Suppress("DEPRECATION")
            return if (subID < 0) SmsManager.getDefault() else SmsManager.getSmsManagerForSubscriptionId(subID)
        }
        val manager = context.getSystemService(SmsManager::class.java)
        return if (subID < 0) manager else manager.createForSubscriptionId(subID)
    }

    private fun appendsTransaction(context: Context, subID: Int) = runCatching {
        manager(context, subID).carrierConfigValues.getBoolean(SmsManager.MMS_CONFIG_APPEND_TRANSACTION_ID)
    }.getOrDefault(false)

    /** The SIM's own number, where it says it. */
    private fun simNumbers(context: Context, subID: Int): List<String> = runCatching {
        val number = if (Build.VERSION.SDK_INT >= 33) {
            val sims = context.getSystemService(SubscriptionManager::class.java)
            sims.getPhoneNumber(if (subID < 0) SubscriptionManager.getDefaultSmsSubscriptionId() else subID)
        } else {
            val phone = context.getSystemService(TelephonyManager::class.java)
            @Suppress("DEPRECATION")
            (if (subID < 0) phone else phone.createForSubscriptionId(subID)).line1Number
        }
        listOfNotNull(number?.takeIf { it.isNotBlank() })
    }.getOrDefault(emptyList())
}

/** The system delivers a picture message's notice here while Pigeon is the SMS app. */
class MmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION) return
        val push = intent.getByteArrayExtra("data") ?: return
        val sub = intent.getIntExtra("subscription", -1)
        val app = context.applicationContext
        val pending = goAsync()
        thread {
            try {
                MmsReceive.arrived(app, push, sub)
            } finally {
                pending.finish()
            }
        }
    }
}

/** The system's answer to a download. */
class MmsDownloadedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val (row, token) = intent.data?.schemeSpecificPart?.split('/')?.takeIf { it.size == 2 } ?: return
        val id = row.toLongOrNull() ?: return
        val ok = resultCode == Activity.RESULT_OK
        val app = context.applicationContext
        val pending = goAsync()
        thread {
            try {
                MmsReceive.result(app, id, token, ok)
            } finally {
                pending.finish()
            }
        }
    }
}

/** The files the system's messaging service reads and writes, by a grant for one of them at a time. */
class MmsFileProvider : ContentProvider() {
    override fun onCreate() = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val name = uri.lastPathSegment.orEmpty()
        require(NAME.matches(name)) { "no such file" }
        val dir = File(context!!.cacheDir, "mms-pdu").apply { mkdirs() }
        return ParcelFileDescriptor.open(File(dir, name), ParcelFileDescriptor.parseMode(mode))
    }

    override fun getType(uri: Uri): String? = null
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, order: String?): Cursor? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0

    companion object {
        private val NAME = Regex("[A-Za-z0-9-]+\\.pdu")

        fun uri(context: Context, name: String): Uri = Uri.parse("content://${context.packageName}.mms/$name")
    }
}
