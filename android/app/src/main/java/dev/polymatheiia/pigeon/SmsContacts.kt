package dev.polymatheiia.pigeon

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.PhoneLookup
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** Names and pictures from the phone's contacts, for the numbers that texts are with. Blocks: never on the main thread. */
object SmsContacts {
    private const val FOUND = 50

    /** Whether the contacts may be read. Tests put a fake here. */
    var allowed: (context: Context) -> Boolean = {
        it.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
    }

    /** The name for each address asked about, "" for one that is no contact's: every thread is asked at every read. */
    private val names = ConcurrentHashMap<String, String>()

    /** The contacts changed. */
    fun forget() = names.clear()

    fun name(context: Context, address: String): String? {
        if (!allowed(context)) return null
        return names.getOrPut(address) { lookup(context, address, PhoneLookup.DISPLAY_NAME).orEmpty() }.ifEmpty { null }
    }

    /** The path of the contact's picture, sealed as every other one is, or "". */
    fun picture(context: Context, address: String): String {
        if (!allowed(context)) return ""
        val thumbnail = lookup(context, address, PhoneLookup.PHOTO_THUMBNAIL_URI) ?: return ""
        return runCatching {
            val file = File(File(context.cacheDir, "sms-contacts").apply { mkdirs() }, "n" + address.filter(Char::isDigit) + Vault.SUFFIX)
            context.contentResolver.openInputStream(Uri.parse(thumbnail))!!.use { from ->
                Vault.write(context, file) { from.copyTo(it) }
            }
            file.path
        }.getOrDefault("")
    }

    /** Contacts by name or number, each number once. */
    fun find(context: Context, query: String): List<Person> {
        if (query.isBlank() || !allowed(context)) return emptyList()
        val uri = Uri.withAppendedPath(Phone.CONTENT_FILTER_URI, Uri.encode(query.trim()))
        val found = LinkedHashMap<String, Person>()
        context.contentResolver.query(uri, arrayOf(Phone.NUMBER, Phone.DISPLAY_NAME), null, null, Phone.DISPLAY_NAME)?.use {
            while (found.size < FOUND && it.moveToNext()) {
                val number = it.getString(0) ?: continue
                if (SmsStore.isNumber(number)) found.putIfAbsent(number.filter(Char::isDigit), Person(number, it.getString(1) ?: number))
            }
        }
        return found.values.toList()
    }

    private fun lookup(context: Context, address: String, column: String): String? {
        if (!SmsStore.isNumber(address)) return null
        val uri = Uri.withAppendedPath(PhoneLookup.CONTENT_FILTER_URI, Uri.encode(address))
        return context.contentResolver.query(uri, arrayOf(column), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }
}
