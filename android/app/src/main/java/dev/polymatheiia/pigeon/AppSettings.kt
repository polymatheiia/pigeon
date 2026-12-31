package dev.polymatheiia.pigeon

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

enum class ThemeChoice(val label: String) { SYSTEM("Follow the system"), LIGHT("Light"), DARK("Dark") }

enum class Density(val label: String, val percent: Int) {
    COMPACT("Compact", 80),
    COMFORTABLE("Comfortable", 100),
    SPACIOUS("Spacious", 125),
}

enum class BackgroundKind { NONE, COLOUR, PICTURE }

/**
 * One setting of the schema: its key, the type it is stored in (the type of [default]: Int, Boolean or String), what
 * a getter gives when nothing usable is stored, [clean] (what a getter makes of a stored value that is out of range) and
 * [valid] (whether a value from a backup is taken in at all). The getters, the export and the import all read this.
 */
class Setting<T : Any>(
    val key: String,
    val default: T,
    val valid: (T) -> Boolean = { true },
    val clean: (T) -> T = { it },
) {
    /** True when [value] is of the stored type and valid: the test an imported entry must pass. */
    @Suppress("UNCHECKED_CAST")
    fun accepts(value: Any?): Boolean = when (default) {
        is Int -> value is Int
        is Boolean -> value is Boolean
        else -> value is String
    } && valid(value as T)
}

private fun colour(key: String) = Setting(key, PaletteGenerator.DEFAULT_ACCENT)

private inline fun <reified E : Enum<E>> choice(key: String, default: E) =
    Setting(key, default.name, valid = { name -> enumValues<E>().any { it.name == name } })

/**
 * How the app looks, as the owner chose it, in app-private preferences. Every getter returns a usable value even if
 * the stored one is damaged or came from a backup, so a bad value can never break a screen. [SCHEMA] is the one list
 * of settings that the getters, the export and the import read.
 */
class AppSettings(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE))

    var theme: ThemeChoice
        get() = enumOf(THEME, ThemeChoice.SYSTEM)
        set(value) = set(THEME, value.name)

    var accent: Int
        get() = get(ACCENT) or (0xFF shl 24)
        set(value) = set(ACCENT, value or (0xFF shl 24))

    /** Off by default: one accent for everything, and each network is told by its text mark. */
    var networkColours: Boolean
        get() = get(NETWORK_COLOURS)
        set(value) = set(NETWORK_COLOURS, value)

    /** The colour the owner picked for a network, before it is fitted to a theme; null for the generated one. */
    fun networkColour(network: String): Int? =
        runCatching { if (prefs.contains(NET + network)) prefs.getInt(NET + network, 0) or (0xFF shl 24) else null }.getOrNull()

    fun setNetworkColour(network: String, colour: Int?) {
        if (colour == null) prefs.edit().remove(NET + network).apply() else put(NET + network, colour or (0xFF shl 24))
    }

    /** Percent of the system's text size. */
    var textPercent: Int
        get() = get(TEXT)
        set(value) = set(TEXT, value)

    var bubbleRadiusDp: Int
        get() = get(RADIUS)
        set(value) = set(RADIUS, value.coerceIn(0, MAX_RADIUS))

    var density: Density
        get() = enumOf(DENSITY, Density.COMFORTABLE)
        set(value) = set(DENSITY, value.name)

    var backgroundKind: BackgroundKind
        get() = enumOf(BG_KIND, BackgroundKind.NONE)
        set(value) = set(BG_KIND, value.name)

    /** Index into [Backgrounds.HUES]. */
    var backgroundColour: Int
        get() = get(BG_COLOUR)
        set(value) = set(BG_COLOUR, value)

    /** How much a picture is covered, in percent; the screens never go below what keeps the text readable. */
    var dimPercent: Int
        get() = get(BG_DIM)
        set(value) = set(BG_DIM, value.coerceIn(0, 95))

    /**
     * Off by default: a notification shows only that a message came while the phone is locked. On, it shows the
     * sender and the text, as before.
     */
    var lockScreenText: Boolean
        get() = get(LOCK_TEXT)
        set(value) = set(LOCK_TEXT, value)

    /** The screens are covered until the owner is known: see [AppLock]. */
    var appLock: Boolean
        get() = get(APP_LOCK)
        set(value) = set(APP_LOCK, value)

    /** The owner's "show sender and text in notifications": off, they name nobody. The key is older than that meaning. */
    var lockedNotificationText: Boolean
        get() = get(LOCKED_TEXT)
        set(value) = set(LOCKED_TEXT, value)

    val quietNotifications: Boolean get() = !lockedNotificationText

    /**
     * Every window is sealed against assistants, screenshots and the recent-apps card (see [seal]). On unless the owner
     * turned it off; with the lock on it is in force anyway.
     */
    var hideScreens: Boolean
        get() = get(HIDE_SCREENS)
        set(value) = set(HIDE_SCREENS, value)

    /** Matrix: others are told what the owner has read. Off, only their own devices are. */
    var matrixReadReceipts: Boolean
        get() = get(MATRIX_RECEIPTS)
        set(value) = set(MATRIX_RECEIPTS, value)

    /** Matrix: others see that the owner is typing. */
    var matrixTyping: Boolean
        get() = get(MATRIX_TYPING)
        set(value) = set(MATRIX_TYPING, value)

    /** Matrix: no message key goes to a device that its owner has not verified. */
    var matrixOnlyVerified: Boolean
        get() = get(MATRIX_ONLY_VERIFIED)
        set(value) = set(MATRIX_ONLY_VERIFIED, value)

    /**
     * What goes in a backup, as one string: every setting of the schema that was chosen. The picture is not in it (it
     * is a file, not a setting), so a restored picture background falls back to none.
     */
    fun export(): Map<String, String> {
        val json = JSONObject()
        for ((key, value) in prefs.all) {
            if (key == BG_KIND.key && value == BackgroundKind.PICTURE.name) continue
            // A privacy default is not restored: a new phone starts with no message text on the lock screen.
            if (key in PRIVACY) continue
            if (!known(key, value)) continue
            json.put(key, value)
        }
        return if (json.length() == 0) emptyMap() else mapOf(BACKUP_KEY to json.toString())
    }

    /** Takes a backup's settings in; what is already chosen on this install stays. Anything unreadable is skipped. */
    fun import(extras: Map<String, String>) {
        val json = runCatching { JSONObject(extras[BACKUP_KEY] ?: return) }.getOrNull() ?: return
        val edit = prefs.edit()
        for (key in json.keys()) {
            if (prefs.contains(key) || key in PRIVACY) continue
            // Only a key of the schema, in its type and valid: anything else would be stored and then break every screen
            // at start.
            val value = json.opt(key)
            if (!known(key, value)) continue
            when (value) {
                is Int -> edit.putInt(key, value)
                is Boolean -> edit.putBoolean(key, value)
                is String -> edit.putString(key, value)
            }
        }
        edit.apply()
    }

    fun clear() {
        prefs.edit().clear().apply()
    }

    /** True for a key of the schema (or a network's colour) with a value of its type that it accepts. */
    private fun known(key: String, value: Any?): Boolean =
        if (key.startsWith(NET)) key.removePrefix(NET) in NETWORKS && value is Int
        else SCHEMA.firstOrNull { it.key == key }?.accepts(value) == true

    @Suppress("UNCHECKED_CAST")
    private fun <T : Any> get(setting: Setting<T>): T {
        val stored: Any? = runCatching {
            when (setting.default) {
                is Int -> prefs.getInt(setting.key, setting.default)
                is Boolean -> prefs.getBoolean(setting.key, setting.default)
                else -> prefs.getString(setting.key, setting.default as String)
            }
        }.getOrNull()
        return setting.clean((stored ?: setting.default) as T)
    }

    private fun set(setting: Setting<*>, value: Any) = put(setting.key, value)

    private fun put(key: String, value: Any) {
        val edit = prefs.edit()
        when (value) {
            is Int -> edit.putInt(key, value)
            is Boolean -> edit.putBoolean(key, value)
            else -> edit.putString(key, value as String)
        }
        edit.apply()
    }

    private inline fun <reified E : Enum<E>> enumOf(setting: Setting<String>, fallback: E): E =
        runCatching { enumValueOf<E>(get(setting)) }.getOrDefault(fallback)

    companion object {
        const val FILE = "look"
        const val BACKUP_KEY = "look"
        val TEXT_PERCENTS = listOf(85, 100, 115, 130, 150)
        const val DEFAULT_RADIUS = 12
        const val MAX_RADIUS = 24
        const val DEFAULT_DIM = 40
        val NETWORKS = listOf("messenger", "telegram", "instagram", "whatsapp", "matrix", "simplex", "signal", "sms")

        private const val NET = "net_"
        private val THEME = choice("theme", ThemeChoice.SYSTEM)
        private val ACCENT = colour("accent")
        private val NETWORK_COLOURS = Setting("networkColours", false)
        private val TEXT = Setting("text", 100, valid = { it in TEXT_PERCENTS }, clean = { v -> TEXT_PERCENTS.minByOrNull { Math.abs(it - v) }!! })
        private val RADIUS = Setting("radius", DEFAULT_RADIUS, valid = { it in 0..MAX_RADIUS }, clean = { it.coerceIn(0, MAX_RADIUS) })
        private val DENSITY = choice("density", Density.COMFORTABLE)
        private val BG_KIND = choice("bgKind", BackgroundKind.NONE)
        private val BG_COLOUR = Setting("bgColour", 0, valid = { it in Backgrounds.HUES.indices }, clean = { it.coerceIn(0, Backgrounds.HUES.size - 1) })
        private val BG_DIM = Setting("bgDim", DEFAULT_DIM, valid = { it in 0..95 }, clean = { it.coerceIn(0, 95) })
        private val LOCK_TEXT = Setting("lockScreenText", false)

        private val APP_LOCK = Setting("appLock", false)
        private val LOCKED_TEXT = Setting("lockedNotificationText", false)
        private val HIDE_SCREENS = Setting("hideScreens", true)
        private val MATRIX_RECEIPTS = Setting("matrixReadReceipts", true)
        private val MATRIX_TYPING = Setting("matrixTyping", false)
        private val MATRIX_ONLY_VERIFIED = Setting("matrixOnlyVerified", true)

        /** Chosen on each phone, and in no backup. */
        private val PRIVACY = listOf(LOCK_TEXT, APP_LOCK, LOCKED_TEXT, HIDE_SCREENS, MATRIX_TYPING, MATRIX_ONLY_VERIFIED).map { it.key }

        /** Every setting there is, bar the colours of networks (a key per network, see [NETWORKS]). */
        val SCHEMA: List<Setting<*>> =
            listOf(THEME, ACCENT, NETWORK_COLOURS, TEXT, RADIUS, DENSITY, BG_KIND, BG_COLOUR, BG_DIM, LOCK_TEXT, APP_LOCK, LOCKED_TEXT, HIDE_SCREENS,
                MATRIX_RECEIPTS, MATRIX_TYPING, MATRIX_ONLY_VERIFIED)
    }
}
