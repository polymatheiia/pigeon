package dev.polymatheiia.pigeon

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import kotlin.concurrent.thread

/** What is done with a text that arrives. It needs no engine, vault or app lock. */
object SmsReceive {
    /** Stores the parts of one message as one. Returns its id, or null when it was not stored. */
    fun handle(context: Context, parts: List<Incoming>): String? {
        val first = parts.firstOrNull() ?: return null
        return SmsStore.insertIncoming(context, first.copy(body = parts.joinToString("") { it.body }))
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
