package dev.polymatheiia.pigeon

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import java.io.File
import java.util.UUID
import kotlin.concurrent.thread

/** A picture message's notice. Until it can be downloaded, the notice is kept as it came. */
class MmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.WAP_PUSH_DELIVER_ACTION) return
        val push = intent.getByteArrayExtra("data") ?: return
        val app = context.applicationContext
        val pending = goAsync()
        thread {
            try {
                val dir = File(app.filesDir, "mms-waiting")
                dir.mkdirs()
                File(dir, "${UUID.randomUUID()}.pdu").writeBytes(push)
            } finally {
                pending.finish()
            }
        }
    }
}
