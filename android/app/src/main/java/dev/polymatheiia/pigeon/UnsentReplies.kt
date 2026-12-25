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

    /** Each reply is kept by itself, one to a line: a new one needs no opening of those before it. */
    fun add(slot: Slot, text: String, network: String? = null) {
        // A Keystore that fails costs the draft, not the app.
        val kept = runCatching { Base64.encodeToString(wrap.wrap(text.toByteArray()), Base64.NO_WRAP) }.getOrNull() ?: return
        val all = listOfNotNull(prefs.getString(name(slot), null), kept).joinToString("\n")
        prefs.edit().putString(name(slot), all).commit()
    }

    private fun open(kept: String): String? =
        runCatching { wrap.unwrap(Base64.decode(kept, Base64.NO_WRAP)) }.getOrNull()?.let { String(it) }

    /**
     * The text, which is then the screen's: it is not given twice. What cannot be opened now stays, for a Keystore that
     * may open it another time.
     */
    fun take(slot: Slot): String? {
        val kept = prefs.getString(name(slot), null) ?: return null
        val (opened, shut) = kept.split('\n').map { it to open(it) }.partition { it.second != null }
        if (opened.isEmpty()) return null
        if (shut.isEmpty()) remove(slot) else prefs.edit().putString(name(slot), shut.joinToString("\n") { it.first }).apply()
        return opened.joinToString("\n") { it.second.orEmpty() }
    }

    fun remove(slot: Slot) {
        if (prefs.contains(name(slot))) prefs.edit().remove(name(slot)).apply()
    }

    /** The network was logged out of. */
    fun forget(network: String) {
        val its = prefs.all.keys.filter { (slotOf(notificationAddress(app, it)) as? Slot.Chat)?.key?.network == network }
        prefs.edit().apply { its.forEach(::remove) }.apply()
    }
}
