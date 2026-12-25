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

    /**
     * Each reply is kept by itself, one to a line: a new one needs no opening of those before it. [network] is where it
     * was to go, which a person's slot does not say; it follows the reply after a space.
     */
    fun add(slot: Slot, text: String, network: String? = null) {
        // A Keystore that fails costs the draft, not the app.
        val kept = runCatching { Base64.encodeToString(wrap.wrap(text.toByteArray()), Base64.NO_WRAP) }.getOrNull() ?: return
        val line = if (network == null) kept else "$kept $network"
        val all = listOfNotNull(prefs.getString(name(slot), null), line).joinToString("\n")
        prefs.edit().putString(name(slot), all).commit()
    }

    private fun open(kept: String): String? =
        runCatching { wrap.unwrap(Base64.decode(kept.substringBefore(' '), Base64.NO_WRAP)) }.getOrNull()?.let { String(it) }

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

    /** The network was logged out of. A person's reply of which it is not known where it was to go goes too. */
    fun forget(network: String) {
        val edit = prefs.edit()
        for ((name, value) in prefs.all) {
            when (val slot = slotOf(notificationAddress(app, name))) {
                is Slot.Chat -> if (slot.key.network == network) edit.remove(name)
                is Slot.Person -> {
                    val others = value.toString().split('\n').filter { it.substringAfter(' ', network) != network }
                    if (others.isEmpty()) edit.remove(name) else edit.putString(name, others.joinToString("\n"))
                }
                null -> {}
            }
        }
        edit.apply()
    }
}
