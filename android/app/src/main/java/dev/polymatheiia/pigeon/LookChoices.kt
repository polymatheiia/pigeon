package dev.polymatheiia.pigeon

/** The answer to "may I use this accent?": both themes are asked, and either one refusing refuses it. */
sealed interface AccentCheck {
    data class Ok(val light: Palette, val dark: Palette, val adjusted: Boolean) : AccentCheck
    data class Refused(val reason: String) : AccentCheck
}

sealed interface NetworkCheck {
    /** [light] and [dark] are the colours as they will be drawn in each theme. */
    data class Ok(val light: Int, val dark: Int, val adjusted: Boolean) : NetworkCheck
    data class Refused(val reason: String) : NetworkCheck
}

object LookChoices {
    /** Every network keeps a text mark, so a colour is never the only sign of which network a chat is on. */
    val MARKS = mapOf("messenger" to "M", "telegram" to "T", "instagram" to "I", "whatsapp" to "W", "matrix" to "X", "simplex" to "P", "signal" to "S")

    fun checkAccent(accent: Int): AccentCheck {
        val light = PaletteGenerator.generate(accent, dark = false)
        val dark = PaletteGenerator.generate(accent, dark = true)
        if (light is PaletteResult.Ok && dark is PaletteResult.Ok) {
            return AccentCheck.Ok(light.palette, dark.palette, light.adjusted || dark.adjusted)
        }
        val reasons = listOfNotNull(
            (light as? PaletteResult.Refused)?.reason,
            (dark as? PaletteResult.Refused)?.reason?.takeIf { light !is PaletteResult.Refused || it != light.reason },
        )
        return AccentCheck.Refused(reasons.joinToString(" ") + " Pick a colour that is not so light or so dark.")
    }

    /** The palette for the accent in settings, in one theme; the default if the stored accent is refused (it never is). */
    fun palette(settings: AppSettings, dark: Boolean): Palette =
        ((PaletteGenerator.generate(settings.accent, dark) as? PaletteResult.Ok)
            ?: PaletteGenerator.generate(PaletteGenerator.DEFAULT_ACCENT, dark) as PaletteResult.Ok).palette

    /** Checks the colour against what it will sit on in both themes: the surfaces, the bubble and the backgrounds. */
    fun checkNetwork(network: String, colour: Int, accent: Int): NetworkCheck {
        val name = NetworkKind.entries.firstOrNull { it.id == network }?.label ?: networkLabel(network)
        val fitted = listOf(false, true).map { dark ->
            val p = (PaletteGenerator.generate(accent, dark) as? PaletteResult.Ok)?.palette
                ?: return NetworkCheck.Refused("The accent colour is not usable, so $name cannot be checked.")
            val against = listOf(p.surface, p.surfaceContainerLow, p.surfaceContainer, p.surfaceContainerHigh, p.accentContainer) +
                Backgrounds.offered(dark, p).map { it.second }
            PaletteGenerator.fit(colour, dark, against, name)
        }
        fitted.filterIsInstance<FitResult.Refused>().firstOrNull()?.let {
            return NetworkCheck.Refused(it.reason + " Pick a colour that is not so light or so dark.")
        }
        val (light, dark) = fitted.map { it as FitResult.Ok }
        return NetworkCheck.Ok(light.colour, dark.colour, light.adjusted || dark.adjusted)
    }

    /** The letter that stands for a network in a row: its kind's, else the first letter of its name. */
    fun markLetter(network: String, label: String): String =
        MARKS[Accounts.kindOf(network)?.id ?: network] ?: label.take(1).uppercase()

    /** The palette as drawn: the accent's, with the networks' own colours if they are switched on and pass the check. */
    fun resolved(settings: AppSettings, dark: Boolean): Palette {
        // Rows ask for it on every scroll: the same settings give the same palette, so it is made once.
        val key = listOf(settings.accent, dark, settings.networkColours) + AppSettings.NETWORKS.map { settings.networkColour(it) }
        synchronized(memo) { if (memo.first == key) return memo.second!! }
        return compute(settings, dark).also { made -> synchronized(memo) { memo = key to made } }
    }

    private var memo: Pair<List<Any?>, Palette?> = emptyList<Any?>() to null

    /** How many palettes were made; a test counts them. */
    internal val computations = java.util.concurrent.atomic.AtomicInteger()

    private fun compute(settings: AppSettings, dark: Boolean): Palette {
        computations.incrementAndGet()
        val base = palette(settings, dark)
        if (!settings.networkColours) return base
        fun mine(network: String, generated: Int): Int {
            val chosen = settings.networkColour(network) ?: return generated
            val ok = checkNetwork(network, chosen, settings.accent) as? NetworkCheck.Ok ?: return generated
            return if (dark) ok.dark else ok.light
        }
        return base.copy(
            networkMessenger = mine("messenger", base.networkMessenger),
            networkTelegram = mine("telegram", base.networkTelegram),
            networkInstagram = mine("instagram", base.networkInstagram),
            networkWhatsapp = mine("whatsapp", base.networkWhatsapp),
            networkMatrix = mine("matrix", base.networkMatrix),
            networkSimplex = mine("simplex", base.networkSimplex),
            networkSignal = mine("signal", base.networkSignal),
        )
    }
}

/** "#2F5DA8" or "2f5da8" as an opaque colour; null if it is not six hex digits. */
fun parseColour(text: String): Int? {
    val digits = text.trim().removePrefix("#")
    if (digits.length != 6 || !digits.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
    return (0xFF shl 24) or digits.toInt(16)
}

fun colourText(colour: Int): String = String.format("#%06X", colour and 0xFFFFFF)

/** Accents offered as a start; each is checked like any other. */
val ACCENT_PRESETS = listOf(
    "Blue" to 0xFF2F5DA8.toInt(),
    "Teal" to 0xFF0F766E.toInt(),
    "Green" to 0xFF2E7D32.toInt(),
    "Amber" to 0xFFB45309.toInt(),
    "Red" to 0xFFB3261E.toInt(),
    "Violet" to 0xFF6D3FBF.toInt(),
)
