package dev.polymatheiia.pigeon

import android.content.ContentUris
import android.os.Build
import android.provider.Telephony
import org.junit.Assume.assumeTrue

/** The tests here write and delete messages of the phone, so they run only on an emulator. */
fun assumeSmsEmulator() {
    assumeTrue("built without -PsmsRole=true", SmsRole.offered(context))
    check(Build.HARDWARE == "ranchu") { "SMS tests run only on an emulator" }
}

fun holdSmsRole() {
    // Tests other than these run without it: see [TestHooks].
    SmsRole.heldForTest = null
    shell("cmd role add-role-holder android.app.role.SMS ${context.packageName}")
    eventually { check(SmsRole.held(context)) { "the SMS role was not given" } }
}

/** Removes the messages a test wrote, each by its own id ("s<row>"), and no others. */
fun deleteSms(ids: List<String>) {
    for (id in ids) {
        val uri = ContentUris.withAppendedId(Telephony.Sms.CONTENT_URI, id.removePrefix("s").toLong())
        context.contentResolver.delete(uri, null, null)
    }
}

/** A message as the store has it, received unless [type] says otherwise. Returns its id ("s<row>"). */
fun putSms(
    address: String, body: String, atMS: Long,
    type: Int = Telephony.Sms.MESSAGE_TYPE_INBOX, read: Boolean = true,
): String {
    val values = android.content.ContentValues().apply {
        put(Telephony.Sms.ADDRESS, address)
        put(Telephony.Sms.BODY, body)
        put(Telephony.Sms.DATE, atMS)
        put(Telephony.Sms.TYPE, type)
        put(Telephony.Sms.READ, if (read) 1 else 0)
        put(Telephony.Sms.SEEN, if (read) 1 else 0)
    }
    return "s" + context.contentResolver.insert(Telephony.Sms.CONTENT_URI, values)!!.lastPathSegment
}
