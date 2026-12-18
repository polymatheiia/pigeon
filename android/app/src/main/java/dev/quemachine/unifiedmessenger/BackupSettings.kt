package dev.quemachine.unifiedmessenger

import android.content.Context
import android.content.SharedPreferences

/** After this long without a finished backup the owner is told. */
const val STALE_AFTER_MS = 3 * 24 * 60 * 60 * 1000L

/**
 * What the owner chose for the backup, in app-private storage: the folder, when it was set up and when a backup
 * last finished. No key and no passphrase.
 */
class BackupSettings(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences("backup", Context.MODE_PRIVATE))

    val folder: String? get() = prefs.getString(FOLDER, null)
    val configured: Boolean get() = folder != null
    val lastOkMS: Long get() = prefs.getLong(LAST_OK, 0)
    val configuredMS: Long get() = prefs.getLong(CONFIGURED, 0)

    /** A short note on why the last run failed, or "". It never holds message text. */
    val lastFailure: String get() = prefs.getString(FAILURE, "") ?: ""

    fun configure(folder: String, nowMS: Long) {
        prefs.edit().putString(FOLDER, folder).putLong(CONFIGURED, nowMS).putString(FAILURE, "").apply()
    }

    fun succeeded(nowMS: Long) {
        prefs.edit().putLong(LAST_OK, nowMS).putString(FAILURE, "").apply()
    }

    fun failed(note: String) {
        prefs.edit().putString(FAILURE, note).apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    /** True once three days have passed since the last finished backup, or since it was set up if none finished. */
    fun stale(nowMS: Long): Boolean = configured && nowMS - maxOf(lastOkMS, configuredMS) > STALE_AFTER_MS

    private companion object {
        const val FOLDER = "folder"
        const val LAST_OK = "lastOk"
        const val CONFIGURED = "configured"
        const val FAILURE = "failure"
    }
}
