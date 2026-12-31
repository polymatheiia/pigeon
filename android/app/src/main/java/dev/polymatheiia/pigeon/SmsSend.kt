package dev.polymatheiia.pigeon

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Log
import kotlin.concurrent.thread

/** Texts going out. Nothing here sends without the owner asking, and nothing is sent twice. */
object SmsSend {
    /** Hands the parts to the phone. Tests put a fake here. */
    var transport: (context: Context, address: String, parts: List<String>, subID: Int, done: List<PendingIntent>) -> Unit =
        { context, address, parts, subID, done ->
            manager(context, subID).sendMultipartTextMessage(address, null, ArrayList(parts), ArrayList(done), null)
        }

    /** Whether the phone still has this SIM. Tests put a fake here. */
    var active: (context: Context, subID: Int) -> Boolean = { context, subID ->
        // Without the permission to ask, the phone's own choice is the safe one.
        runCatching { context.getSystemService(SubscriptionManager::class.java).getActiveSubscriptionInfo(subID) != null }
            .getOrDefault(false)
    }

    class Sim(val id: Int, val name: String)

    /** The SIMs that are active now. Tests put a fake here. */
    var sims: (context: Context) -> List<Sim> = { context ->
        // Without the permission to ask, there is nothing to choose among.
        runCatching {
            context.getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList.orEmpty().map {
                Sim(it.subscriptionId, it.displayName?.toString().orEmpty().ifBlank { "SIM ${it.simSlotIndex + 1}" })
            }
        }.getOrDefault(emptyList())
    }

    /** The SIM the phone itself sends texts with, or -1 when it has none. Tests put a fake here. */
    var defaultSim: () -> Int = { SubscriptionManager.getDefaultSmsSubscriptionId() }

    /** The owner's choice of SIM for a thread: it holds until a newer message is received there. */
    fun pick(context: Context, threadID: String, subID: Int) {
        picks(context).edit().putInt(threadID, subID).putLong("$threadID:at", SmsStore.lastReceived(context, threadID).first).apply()
    }

    private fun picks(context: Context) = context.getSharedPreferences("sms-sim", Context.MODE_PRIVATE)

    /** How many parts of each message are out, and how each has fared. Without address or text. */
    private fun progress(context: Context) = context.getSharedPreferences("sms-sending", Context.MODE_PRIVATE)

    /**
     * Writes the message to the store as pending and hands it over. Returns its id; how it ends is in its status.
     * Never on the main thread.
     */
    @Synchronized
    fun send(context: Context, address: String, text: String): String {
        check(SmsRole.held(context)) { context.getString(R.string.sms_not_default) }
        require(SmsStore.isNumber(address)) { context.getString(R.string.sms_no_reply) }
        val subID = subFor(context, SmsStore.threadFor(context, address))
        val id = SmsStore.insertOutgoing(context, address, text, subID)
        // Nothing left of an earlier message under this ID counts for this one.
        forget(context, id)
        try {
            val parts = manager(context, subID).divideMessage(text)
            // The store gives a deleted row's ID out again: the answer must name this send, not only the row.
            val token = java.util.UUID.randomUUID().toString()
            progress(context).edit().putInt(id, parts.size).putString("$id:token", token).commit()
            val done = parts.indices.map { part ->
                PendingIntent.getBroadcast(
                    context, 0,
                    Intent(context, SmsSentReceiver::class.java).setData(Uri.parse("um-sms://sent/$id/$part/$token")),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            }
            transport(context, address, parts, subID, done)
        } catch (e: Exception) {
            // The row stays, as failed: the owner sees it and may send it again.
            SmsStore.setSent(context, id, sent = false)
            progress(context).edit().remove(id).commit()
            postSmsNotSent(context)
        }
        return id
    }

    /** Sends a failed message again, in place of the old one. */
    @Synchronized
    fun retry(context: Context, id: String): String {
        val failed = checkNotNull(SmsStore.failed(context, id)) { "There is no failed message to send again." }
        val again = send(context, failed.first, failed.second)
        SmsStore.delete(context, id)
        forget(context, id)
        return again
    }

    /**
     * The SIM a message of the thread goes from. With two active: the owner's choice while nothing newer was received,
     * then the SIM of the last received message, the phone's default for texts, the first one. With fewer: the SIM of
     * the last received message, or -1 (the phone's own choice) when it is not known or gone.
     */
    fun subFor(context: Context, threadID: String): Int {
        val (at, last) = SmsStore.lastReceived(context, threadID)
        val there = sims(context).map { it.id }
        if (there.size < 2) return last.takeIf { it >= 0 && active(context, it) } ?: -1
        val picks = picks(context)
        val picked = picks.getInt(threadID, -1).takeIf { it in there && at <= picks.getLong("$threadID:at", 0) }
        return picked ?: last.takeIf { it in there } ?: defaultSim().takeIf { it in there } ?: there.first()
    }

    /** The answer for one part. A message is sent when every part is, and failed while any part has failed. */
    @Synchronized
    fun result(context: Context, id: String, part: Int, token: String, ok: Boolean) {
        val progress = progress(context)
        val count = progress.getInt(id, 0)
        if (count == 0 || progress.getString("$id:token", null) != token) return
        val failedBefore = (0 until count).any { !progress.getBoolean("$id:$it", true) }
        progress.edit().putBoolean("$id:$part", ok).commit()
        val answers = (0 until count).map { if (progress.contains("$id:$it")) progress.getBoolean("$id:$it", false) else null }
        when {
            answers.all { it == true } -> {
                SmsStore.setSent(context, id, sent = true)
                forget(context, id)
            }
            answers.any { it == false } -> {
                SmsStore.setSent(context, id, sent = false)
                // It may have gone from a call screen, with no thread open to show it.
                if (!failedBefore) postSmsNotSent(context)
            }
        }
    }

    /** Stops waiting for the answer on a message. */
    @Synchronized
    fun forget(context: Context, id: String) {
        val progress = progress(context)
        val edit = progress.edit()
        progress.all.keys.filter { it == id || it.startsWith("$id:") }.forEach { edit.remove(it) }
        edit.commit()
    }

    @Suppress("DEPRECATION")
    private fun manager(context: Context, subID: Int): SmsManager {
        if (android.os.Build.VERSION.SDK_INT < 31) {
            return if (subID < 0) SmsManager.getDefault() else SmsManager.getSmsManagerForSubscriptionId(subID)
        }
        val manager = context.getSystemService(SmsManager::class.java)
        return if (subID < 0) manager else manager.createForSubscriptionId(subID)
    }
}

/** The phone's answer for one part of a message. Not exported. */
class SmsSentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val (id, part, token) = intent.data?.pathSegments?.takeIf { it.size == 3 } ?: return
        val number = part.toIntOrNull() ?: return
        val ok = resultCode == Activity.RESULT_OK
        val app = context.applicationContext
        // It writes to the store, and waits for a send that is writing to it.
        val pending = goAsync()
        thread {
            try {
                SmsSend.result(app, id, number, token, ok)
            } catch (e: Exception) {
                Log.w("SmsSentReceiver", "an answer was not stored: ${e.javaClass.simpleName}")
            } finally {
                pending.finish()
            }
        }
    }
}
