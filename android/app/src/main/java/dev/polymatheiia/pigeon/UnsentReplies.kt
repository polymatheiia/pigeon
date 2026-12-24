package dev.polymatheiia.pigeon

import android.content.Context
import android.util.Base64

private const val ALIAS = "unsent-replies"

/**
 * What was typed into a notification and did not go out, until the chat is opened. It is kept here and not in the
 * notification, which other apps can read; encrypted, because it is the text of a message.
 */
internal class UnsentReplies(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("unsent-replies", Context.MODE_PRIVATE)
    private val wrap = KeystoreWrap(ALIAS)

    private fun name(slot: Slot) = notificationTag(app, slotUri(slot))

    fun add(slot: Slot, text: String) {
        val all = listOfNotNull(get(slot), text).joinToString("\n")
        // A Keystore that fails costs the draft, not the app.
        val kept = runCatching { Base64.encodeToString(wrap.wrap(all.toByteArray()), Base64.NO_WRAP) }.getOrNull() ?: return
        prefs.edit().putString(name(slot), kept).commit()
    }

    private fun get(slot: Slot): String? = prefs.getString(name(slot), null)?.let { kept ->
        wrap.unwrapOrNull(Base64.decode(kept, Base64.NO_WRAP))?.let { String(it) }
    }

    /** The text, which is then the screen's: it is not given twice. */
    fun take(slot: Slot): String? = get(slot).also { remove(slot) }

    fun remove(slot: Slot) {
        if (prefs.contains(name(slot))) prefs.edit().remove(name(slot)).apply()
    }

    /** The network was logged out of. */
    fun forget(network: String) {
        val its = prefs.all.keys.filter { (slotOf(notificationAddress(app, it)) as? Slot.Chat)?.key?.network == network }
        prefs.edit().apply { its.forEach(::remove) }.apply()
    }
}
