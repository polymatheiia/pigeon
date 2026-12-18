package dev.quemachine.unifiedmessenger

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

/** The launcher icons the owner can pick from: one activity alias each in the manifest, exactly one enabled. */
enum class AppIcon(val alias: String, val label: String) {
    BLUE(".IconBlue", "Blue"),
    GREEN(".IconGreen", "Green"),
    VIOLET(".IconViolet", "Violet"),
    GRAPHITE(".IconGraphite", "Graphite"),
}

/**
 * How the app looks, as the owner chose it, in app-private preferences. Every getter returns a usable value even if
 * the stored one is damaged or came from a backup, so a bad value can never break a screen.
 */
class AppSettings(private val prefs: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE))

    var theme: ThemeChoice
        get() = enumOf(THEME, ThemeChoice.SYSTEM)
        set(value) = put(THEME, value.name)

    var accent: Int
        get() = prefs.getInt(ACCENT, PaletteGenerator.DEFAULT_ACCENT) or (0xFF shl 24)
        set(value) = put(ACCENT, value or (0xFF shl 24))

    /** Off by default: one accent for everything, and each network is told by its text mark. */
    var networkColours: Boolean
        get() = prefs.getBoolean(NETWORK_COLOURS, false)
        set(value) = put(NETWORK_COLOURS, value)

    /** The colour the owner picked for a network, before it is fitted to a theme; null for the generated one. */
    fun networkColour(network: String): Int? =
        if (prefs.contains(NET + network)) prefs.getInt(NET + network, 0) or (0xFF shl 24) else null

    fun setNetworkColour(network: String, colour: Int?) {
        if (colour == null) prefs.edit().remove(NET + network).apply() else put(NET + network, colour or (0xFF shl 24))
    }

    /** Percent of the system's text size. */
    var textPercent: Int
        get() = prefs.getInt(TEXT, 100).let { v -> TEXT_PERCENTS.minByOrNull { Math.abs(it - v) }!! }
        set(value) = put(TEXT, value)

    var bubbleRadiusDp: Int
        get() = prefs.getInt(RADIUS, DEFAULT_RADIUS).coerceIn(0, MAX_RADIUS)
        set(value) = put(RADIUS, value.coerceIn(0, MAX_RADIUS))

    var density: Density
        get() = enumOf(DENSITY, Density.COMFORTABLE)
        set(value) = put(DENSITY, value.name)

    var backgroundKind: BackgroundKind
        get() = enumOf(BG_KIND, BackgroundKind.NONE)
        set(value) = put(BG_KIND, value.name)

    /** Index into [Backgrounds.HUES]. */
    var backgroundColour: Int
        get() = prefs.getInt(BG_COLOUR, 0).coerceIn(0, Backgrounds.HUES.size - 1)
        set(value) = put(BG_COLOUR, value)

    /** How much a picture is covered, in percent; the screens never go below what keeps the text readable. */
    var dimPercent: Int
        get() = prefs.getInt(BG_DIM, DEFAULT_DIM).coerceIn(0, 95)
        set(value) = put(BG_DIM, value.coerceIn(0, 95))

    var icon: AppIcon
        get() = enumOf(ICON, AppIcon.BLUE)
        set(value) = put(ICON, value.name)

    /**
     * What goes in a backup, as one string: every setting that was chosen. The picture is not in it (it is a file,
     * not a setting), so a restored picture background falls back to none.
     */
    fun export(): Map<String, String> {
        val json = JSONObject()
        for ((key, value) in prefs.all) {
            if (key == BG_KIND && value == BackgroundKind.PICTURE.name) continue
            json.put(key, value)
        }
        return if (json.length() == 0) emptyMap() else mapOf(BACKUP_KEY to json.toString())
    }

    /** Takes a backup's settings in; what is already chosen on this install stays. Anything unreadable is skipped. */
    fun import(extras: Map<String, String>) {
        val json = runCatching { JSONObject(extras[BACKUP_KEY] ?: return) }.getOrNull() ?: return
        val edit = prefs.edit()
        for (key in json.keys()) {
            if (prefs.contains(key)) continue
            when (val value = json.opt(key)) {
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

    private fun put(key: String, value: Any) {
        val edit = prefs.edit()
        when (value) {
            is Int -> edit.putInt(key, value)
            is Boolean -> edit.putBoolean(key, value)
            else -> edit.putString(key, value as String)
        }
        edit.apply()
    }

    private inline fun <reified E : Enum<E>> enumOf(key: String, fallback: E): E =
        runCatching { enumValueOf<E>(prefs.getString(key, null) ?: return fallback) }.getOrDefault(fallback)

    companion object {
        const val FILE = "look"
        const val BACKUP_KEY = "look"
        val TEXT_PERCENTS = listOf(85, 100, 115, 130, 150)
        const val DEFAULT_RADIUS = 12
        const val MAX_RADIUS = 24
        const val DEFAULT_DIM = 40
        val NETWORKS = listOf("messenger", "telegram", "instagram", "whatsapp")

        private const val THEME = "theme"
        private const val ACCENT = "accent"
        private const val NETWORK_COLOURS = "networkColours"
        private const val NET = "net_"
        private const val TEXT = "text"
        private const val RADIUS = "radius"
        private const val DENSITY = "density"
        private const val BG_KIND = "bgKind"
        private const val BG_COLOUR = "bgColour"
        private const val BG_DIM = "bgDim"
        private const val ICON = "icon"
    }
}
