package dev.polymatheiia.pigeon

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Every colour the screens use, as opaque ARGB ints. The names are the resource names in colors.xml. */
data class Palette(
    val surface: Int,
    val onSurface: Int,
    val surfaceContainerLow: Int,
    val surfaceContainer: Int,
    val surfaceContainerHigh: Int,
    val muted: Int,
    val outline: Int,
    val accent: Int,
    val onAccent: Int,
    val accentContainer: Int,
    val onAccentContainer: Int,
    val danger: Int,
    val dangerContainer: Int,
    val onDangerContainer: Int,
    val bubbleIn: Int,
    val onBubbleIn: Int,
    val bubbleOut: Int,
    val onBubbleOut: Int,
    val networkMessenger: Int,
    val networkTelegram: Int,
    val networkInstagram: Int,
    val networkWhatsapp: Int,
    val networkMatrix: Int,
    val networkSignal: Int,
    val networkSimplex: Int,
    val networkSms: Int,
) {
    /** Resource name to colour, in the order colors.xml lists them. */
    fun tokens(): Map<String, Int> = linkedMapOf(
        "surface" to surface,
        "on_surface" to onSurface,
        "surface_container_low" to surfaceContainerLow,
        "surface_container" to surfaceContainer,
        "surface_container_high" to surfaceContainerHigh,
        "muted" to muted,
        "outline" to outline,
        "accent" to accent,
        "on_accent" to onAccent,
        "accent_container" to accentContainer,
        "on_accent_container" to onAccentContainer,
        "danger" to danger,
        "danger_container" to dangerContainer,
        "on_danger_container" to onDangerContainer,
        "bubble_in" to bubbleIn,
        "on_bubble_in" to onBubbleIn,
        "bubble_out" to bubbleOut,
        "on_bubble_out" to onBubbleOut,
        "network_messenger" to networkMessenger,
        "network_telegram" to networkTelegram,
        "network_instagram" to networkInstagram,
        "network_whatsapp" to networkWhatsapp,
        "network_matrix" to networkMatrix,
        "network_signal" to networkSignal,
        "network_simplex" to networkSimplex,
        "network_sms" to networkSms,
    )
}

/** A single colour fitted to a theme: the same hue and saturation, moved in lightness until it is readable. */
sealed interface FitResult {
    data class Ok(val colour: Int, val adjusted: Boolean) : FitResult
    data class Refused(val reason: String) : FitResult
}

sealed interface PaletteResult {
    /** [adjusted] is true when the accent had to change (in lightness only) to keep its contrast. */
    data class Ok(val palette: Palette, val adjusted: Boolean) : PaletteResult

    /** The accent could not be kept readable without becoming a different colour. */
    data class Refused(val reason: String) : PaletteResult
}

/**
 * One accent in, a whole palette out, for one theme. Text pairs reach 4.5 to 1 and controls (the outline) 3 to 1
 * on every surface they can sit on. An accent that fails is moved along lightness only, keeping its hue and
 * saturation; one that would have to move more than [MAX_SHIFT] is refused. Both themes have to be asked: an accent
 * can be fine in one and refused in the other (white in light, black in dark).
 */
object PaletteGenerator {
    val DEFAULT_ACCENT: Int = 0xFF2F5DA8.toInt()
    const val TEXT = 4.5
    const val CONTROL = 3.0
    const val MAX_SHIFT = 0.5

    // The search aims a little above the rule so that rounding to 8 bits never drops below it.
    private const val TEXT_AIM = 4.55
    private const val CONTROL_AIM = 3.05
    private const val STEP = 0.005

    fun generate(accent: Int, dark: Boolean): PaletteResult {
        val (h, s, l) = toHsl(accent)
        val tint = min(s, 1.0) * if (dark) 0.2 else 0.25
        val surfaceL = if (dark) listOf(0.09, 0.12, 0.15, 0.19) else listOf(0.985, 0.965, 0.945, 0.92)
        val surfaces = surfaceL.map { fromHsl(h, tint, it) }
        val (surface, low, container, high) = surfaces
        val toward = dark.not() // true: darker is the way to more contrast against the surfaces

        val onSurface = solve(h, tint, if (dark) 0.93 else 0.10, toward, surfaces, TEXT_AIM)?.first ?: return fail("text")
        val containerS = min(s, 0.6)
        val accentContainer = fromHsl(h, containerS, if (dark) 0.26 else 0.88)
        // Muted text also sits on the accent container: it is the outgoing bubble, and a time or a hint is on it.
        val muted = solve(h, tint * 2, if (dark) 0.68 else 0.40, toward, surfaces + accentContainer, TEXT_AIM)?.first ?: return fail("muted text")
        val outline = solve(h, tint * 2, if (dark) 0.45 else 0.60, toward, surfaces, CONTROL_AIM)?.first ?: return fail("outline")

        val onAccentContainer = solve(h, containerS, if (dark) 0.90 else 0.12, toward, listOf(accentContainer), TEXT_AIM)?.first
            ?: return fail("text on the accent container")

        val (accentColour, accentL) = solve(h, s, l, toward, surfaces + accentContainer, TEXT_AIM)
            ?: return PaletteResult.Refused("No lightness of this colour is readable on the ${if (dark) "dark" else "light"} theme.")
        if (abs(accentL - l) > MAX_SHIFT) {
            return PaletteResult.Refused(
                "This colour would have to change too much to stay readable on the ${if (dark) "dark" else "light"} theme.",
            )
        }
        val white = fromHsl(h, 0.1, 0.99)
        val black = fromHsl(h, 0.1, 0.06)
        val onAccent = if (contrast(white, accentColour) >= contrast(black, accentColour)) white else black
        if (contrast(onAccent, accentColour) < TEXT) return fail("text on the accent")

        val dangerContainer = fromHsl(0.0, 0.6, if (dark) 0.22 else 0.92)
        val onDangerContainer = solve(0.0, 0.5, if (dark) 0.92 else 0.15, toward, listOf(dangerContainer), TEXT_AIM)?.first
            ?: return fail("text on the danger container")
        val danger = solve(0.0, 0.7, if (dark) 0.70 else 0.40, toward, surfaces + dangerContainer, TEXT_AIM)?.first
            ?: return fail("danger")

        val marks = listOf(265.0, 200.0, 330.0, 140.0, 30.0, 228.0, 85.0, 175.0).map {
            solve(it, 0.65, if (dark) 0.70 else 0.40, toward, surfaces + accentContainer, TEXT_AIM)?.first ?: return fail("network mark")
        }

        return PaletteResult.Ok(
            Palette(
                surface, onSurface, low, container, high, muted, outline,
                accentColour, onAccent, accentContainer, onAccentContainer,
                danger, dangerContainer, onDangerContainer,
                bubbleIn = high, onBubbleIn = onSurface, bubbleOut = accentContainer, onBubbleOut = onAccentContainer,
                networkMessenger = marks[0], networkTelegram = marks[1], networkInstagram = marks[2], networkWhatsapp = marks[3],
                networkMatrix = marks[4], networkSignal = marks[5], networkSimplex = marks[6],
                networkSms = marks[7],
            ),
            adjusted = (accentColour and 0xFFFFFF) != (accent and 0xFFFFFF),
        )
    }

    /**
     * Text-readable ([TEXT] to 1) against every colour in [against], by lightness only; refused if that takes more
     * than [MAX_SHIFT]. For a colour the owner picks that is not the accent (a network's).
     */
    fun fit(colour: Int, dark: Boolean, against: List<Int>, what: String): FitResult {
        val (h, s, l) = toHsl(colour)
        val (fitted, at) = solve(h, s, l, !dark, against, TEXT_AIM)
            ?: return FitResult.Refused("No lightness of this colour is readable for $what on the ${if (dark) "dark" else "light"} theme.")
        if (abs(at - l) > MAX_SHIFT) {
            return FitResult.Refused("This colour would have to change too much to stay readable for $what on the ${if (dark) "dark" else "light"} theme.")
        }
        return FitResult.Ok(fitted, (fitted and 0xFFFFFF) != (colour and 0xFFFFFF))
    }

    private fun fail(what: String) = PaletteResult.Refused("No readable $what could be made for this colour.")

    /** WCAG 2.x contrast ratio of two opaque colours, 1 to 21. */
    fun contrast(a: Int, b: Int): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    private fun luminance(c: Int): Double {
        fun channel(v: Int): Double {
            val x = v / 255.0
            return if (x <= 0.03928) x / 12.92 else ((x + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel((c shr 16) and 0xFF) + 0.7152 * channel((c shr 8) and 0xFF) + 0.0722 * channel(c and 0xFF)
    }

    /**
     * Walks lightness from [start] (darker if [darker]) until the colour reaches [ratio] against every colour in
     * [against]; the colour and the lightness it stopped at, or null if it ran out of lightness.
     */
    private fun solve(h: Double, s: Double, start: Double, darker: Boolean, against: List<Int>, ratio: Double): Pair<Int, Double>? {
        var l = start
        while (l >= -1e-9 && l <= 1.0 + 1e-9) {
            val c = fromHsl(h, s, l.coerceIn(0.0, 1.0))
            if (against.all { contrast(c, it) >= ratio }) return c to l.coerceIn(0.0, 1.0)
            l += if (darker) -STEP else STEP
        }
        return null
    }

    internal fun toHsl(c: Int): Triple<Double, Double, Double> {
        val r = ((c shr 16) and 0xFF) / 255.0
        val g = ((c shr 8) and 0xFF) / 255.0
        val b = (c and 0xFF) / 255.0
        val mx = max(r, max(g, b))
        val mn = min(r, min(g, b))
        val l = (mx + mn) / 2
        val d = mx - mn
        if (d == 0.0) return Triple(0.0, 0.0, l)
        val s = d / (1 - abs(2 * l - 1))
        val h = when (mx) {
            r -> 60 * (((g - b) / d) % 6)
            g -> 60 * ((b - r) / d + 2)
            else -> 60 * ((r - g) / d + 4)
        }
        return Triple((h + 360) % 360, s, l)
    }

    internal fun fromHsl(h: Double, s: Double, l: Double): Int {
        val c = (1 - abs(2 * l - 1)) * s
        val x = c * (1 - abs((h / 60) % 2 - 1))
        val m = l - c / 2
        val (r, g, b) = when {
            h < 60 -> Triple(c, x, 0.0)
            h < 120 -> Triple(x, c, 0.0)
            h < 180 -> Triple(0.0, c, x)
            h < 240 -> Triple(0.0, x, c)
            h < 300 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        fun to8(v: Double) = ((v + m) * 255).roundToInt().coerceIn(0, 255)
        return (0xFF shl 24) or (to8(r) shl 16) or (to8(g) shl 8) or to8(b)
    }
}
