package dev.polymatheiia.pigeon

import android.content.ContentValues
import android.content.Context
import android.provider.Telephony
import android.util.Log

/** A received text, or one part of a long one. [subID] is the SIM it came to, -1 when not said. */
data class Incoming(val address: String, val body: String, val sentMS: Long, val subID: Int)

/** Every read and write of the phone's message store. Blocks: never on the main thread. */
object SmsStore {
    /** The id ("s<row>") the message was stored under, or null when the store did not take it. */
    fun insertIncoming(context: Context, message: Incoming): String? {
        val values = ContentValues().apply {
            put(Telephony.Sms.ADDRESS, message.address)
            put(Telephony.Sms.BODY, message.body)
            put(Telephony.Sms.DATE, System.currentTimeMillis())
            put(Telephony.Sms.DATE_SENT, message.sentMS)
            put(Telephony.Sms.READ, 0)
            put(Telephony.Sms.SEEN, 0)
            put(Telephony.Sms.SUBSCRIPTION_ID, message.subID)
        }
        return try {
            context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values)?.lastPathSegment?.let { "s$it" }
        } catch (e: Exception) {
            // Without the address or the text: they are the owner's.
            Log.w("SmsStore", "a received message was not stored: ${e.javaClass.simpleName}")
            null
        }
    }
}
