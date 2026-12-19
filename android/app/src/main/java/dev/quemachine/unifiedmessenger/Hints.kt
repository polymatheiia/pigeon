package dev.quemachine.unifiedmessenger

import android.content.Context

/** Lines that say how something works, shown until the owner has seen them once. Kept on this phone, not in a backup. */
class Hints(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("hints", Context.MODE_PRIVATE)

    fun seen(hint: String): Boolean = prefs.getBoolean(hint, false)

    fun markSeen(hint: String) {
        prefs.edit().putBoolean(hint, true).apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    companion object {
        /** A press and hold on a chat opens its actions. */
        const val LONG_PRESS = "long_press_chat"
    }
}
