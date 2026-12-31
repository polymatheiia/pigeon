package dev.polymatheiia.pigeon

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** What is done with a text that arrives. It needs no engine, vault or app lock. */
object SmsReceive {
    /** How long the engine gets to open before the notification is posted without it. */
    private const val OPEN_WAIT_S = 5L
    private const val UNSAVED = "sms-unsaved"

    /**
     * Stores the parts of one message as one and says that it came. Returns its id, or null when it was not stored;
     * it is then kept in the app's own files until [retryUnsaved] can store it. Never on the main thread.
     */
    fun handle(context: Context, parts: List<Incoming>): String? {
        val first = parts.firstOrNull() ?: return null
        val message = first.copy(body = parts.joinToString("") { it.body })
        val id = SmsStore.insertIncoming(context, message)
        if (id == null) {
            runCatching { keep(context, message) }
                .onFailure { Log.w("SmsReceive", "a received message was not kept: ${it.javaClass.simpleName}") }
            postSmsNotSaved(context)
        } else {
            announce(context, id)
        }
        return id
    }

    /** Through the engine, which knows mutes, snoozes and the owner's choices; without it, only that something came. */
    internal fun announce(context: Context, id: String) {
        val key = ChatKey(NetworkKind.SMS.id, runCatching { SmsStore.threadOf(context, id) }.getOrNull().orEmpty())
        val tried = CountDownLatch(1)
        val opened = AtomicBoolean()
        thread {
            opened.set(runCatching { Engine.refreshSms(context) }.isSuccess)
            tried.countDown()
        }
        if (tried.await(OPEN_WAIT_S, TimeUnit.SECONDS) && opened.get()) {
            Engine.emit(SourceEvent("message", key, id, notify = true))
        } else {
            postSmsArrived(context, key)
        }
    }

    private fun keep(context: Context, message: Incoming) {
        val dir = File(context.filesDir, UNSAVED).apply { mkdirs() }
        val half = File.createTempFile("sms", ".tmp", dir)
        half.writeText(
            JSONObject().put("address", message.address).put("body", message.body).put("sentMS", message.sentMS)
                .put("subID", message.subID).put("receivedMS", message.receivedMS).toString(),
        )
        check(half.renameTo(File(dir, half.name.removeSuffix(".tmp") + ".json"))) { "not renamed" }
    }

    /** Stores what [handle] could not. Only the SMS app may write, so otherwise it all stays. */
    @Synchronized
    fun retryUnsaved(context: Context) {
        if (!SmsRole.held(context)) return
        for (file in File(context.filesDir, UNSAVED).listFiles { f -> f.name.endsWith(".json") }.orEmpty()) {
            val message = runCatching {
                val o = JSONObject(file.readText())
                Incoming(o.getString("address"), o.getString("body"), o.getLong("sentMS"), o.getInt("subID"), o.getLong("receivedMS"))
            }.getOrNull() ?: continue
            if (SmsStore.insertIncoming(context, message) != null) file.delete()
        }
    }
}

/** The system delivers a text here, and only here, while Pigeon is the SMS app. */
class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_DELIVER_ACTION) return
        val sub = intent.getIntExtra("subscription", -1)
        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent).orEmpty().filterNotNull().map {
            Incoming(it.displayOriginatingAddress.orEmpty(), it.displayMessageBody.orEmpty(), it.timestampMillis, sub)
        }
        val app = context.applicationContext
        val pending = goAsync()
        thread {
            try {
                SmsReceive.handle(app, parts)
            } finally {
                pending.finish()
            }
        }
    }
}
