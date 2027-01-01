package dev.polymatheiia.pigeon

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

    /**
     * The networks whose scopes of the backup were not restored, because no engine was there to take them (an account
     * added after the restore). The owner is asked about each on the Backup screen.
     */
    val owed: Set<String> get() = prefs.getStringSet(OWED, emptySet())?.toSet() ?: emptySet()

    fun owe(scopes: Set<String>) {
        prefs.edit().putStringSet(OWED, scopes).apply()
    }

    /** One at a time: the engines of several accounts are restored side by side. */
    fun paid(scope: String) = synchronized(OWING) { owe(owed - scope) }

    /** Whether the backup keeps the messages that disappear, until their time. Off unless the owner asks. */
    var keepDisappearing: Boolean
        get() = prefs.getBoolean(DISAPPEARING, false)
        set(value) = prefs.edit().putBoolean(DISAPPEARING, value).apply()

    /** Why the folder still holds disappearing messages although they are to be left out, or "". */
    var timedHeld: String
        get() = prefs.getString(TIMED_HELD, "") ?: ""
        set(value) = prefs.edit().putString(TIMED_HELD, value).apply()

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
        val OWING = Any()
        const val FOLDER = "folder"
        const val LAST_OK = "lastOk"
        const val CONFIGURED = "configured"
        const val FAILURE = "failure"
        const val OWED = "owed"
        const val TIMED_HELD = "timedHeld"
        const val DISAPPEARING = "keepDisappearing"
    }
}
