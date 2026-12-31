package dev.polymatheiia.pigeon

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import kotlin.concurrent.thread

/** The call screen's "reply with a message". Only the system may start it, by the permission in the manifest. */
class SmsRespondService : Service() {
    override fun onBind(intent: Intent): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val address = intent?.data?.schemeSpecificPart?.substringBefore('?').orEmpty()
        val text = intent?.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
        val app = applicationContext
        thread {
            try {
                if (address.isNotEmpty() && text.isNotEmpty()) SmsSend.send(app, address, text)
            } catch (e: Exception) {
                Log.w("SmsRespondService", "a reply was not sent: ${e.javaClass.simpleName}")
                postSmsNotSent(app)
            } finally {
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }
}
