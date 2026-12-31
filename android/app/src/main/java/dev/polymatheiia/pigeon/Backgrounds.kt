package dev.polymatheiia.pigeon

import android.content.Context
import android.provider.Settings

/**
 * The chat backgrounds that keep text readable. A plain colour is offered only if every text colour of the palette
 * reaches 4.5 to 1 on it. A picture is covered by a layer in the theme's surface colour, at least as strong as it
 * takes for the worst picture (a pure white or a pure black pixel) to keep the text readable.
 */
object Backgrounds {
    class Choice(val name: String, val hue: Double, val saturation: Double)

    val CHOICES = listOf(
        Choice("Slate", 215.0, 0.12),
        Choice("Sky", 205.0, 0.45),
        Choice("Mint", 150.0, 0.35),
        Choice("Sand", 40.0, 0.45),
        Choice("Rose", 340.0, 0.40),
        Choice("Lilac", 270.0, 0.35),
    )
    val HUES: List<Double> = CHOICES.map { it.hue }

    /** What sits on a background as text: it must stay readable on every offered colour. */
    private fun texts(p: Palette) =
        listOf(p.onSurface, p.muted, p.accent, p.danger, p.networkMessenger, p.networkTelegram, p.networkInstagram, p.networkWhatsapp, p.networkMatrix, p.networkSignal, p.networkSimplex, p.networkSms)

    /** The colour of a choice for a theme, or null if no tint of it keeps this palette readable. */
    fun colour(index: Int, dark: Boolean, palette: Palette): Int? {
        val choice = CHOICES[index.coerceIn(0, CHOICES.size - 1)]
        var l = if (dark) 0.16 else 0.92
        val end = if (dark) 0.07 else 0.985
        while (if (dark) l >= end else l <= end) {
            val c = PaletteGenerator.fromHsl(choice.hue, choice.saturation, l)
            if (texts(palette).all { PaletteGenerator.contrast(it, c) >= PaletteGenerator.TEXT }) return c
            l += if (dark) -0.01 else 0.01
        }
        return null
    }

    /** Every offered colour for a theme, with its index; a choice that cannot keep this palette readable is left out. */
    fun offered(dark: Boolean, palette: Palette): List<Pair<Int, Int>> =
        CHOICES.indices.mapNotNull { i -> colour(i, dark, palette)?.let { i to it } }

    private fun blend(pixel: Int, over: Int, alpha: Double): Int {
        fun ch(shift: Int) = Math.round(((pixel shr shift) and 0xFF) * (1 - alpha) + ((over shr shift) and 0xFF) * alpha).toInt()
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    /** The colour of a picture pixel after the covering layer of [percent]. */
    fun covered(pixel: Int, palette: Palette, percent: Int): Int = blend(pixel, palette.surface, percent / 100.0)

    /** The least cover, in percent, that keeps body and secondary text readable over any picture. */
    fun minimumCover(palette: Palette): Int {
        for (percent in 0..100) {
            val ok = listOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt()).all { pixel ->
                val c = covered(pixel, palette, percent)
                PaletteGenerator.contrast(palette.onSurface, c) >= PaletteGenerator.TEXT &&
                    PaletteGenerator.contrast(palette.muted, c) >= PaletteGenerator.TEXT
            }
            if (ok) return percent
        }
        return 100
    }

    /** What is drawn: the owner's cover, never below the minimum, and solid when the system asks for more contrast. */
    fun cover(chosenPercent: Int, palette: Palette, solid: Boolean): Int =
        if (solid) 100 else maxOf(chosenPercent, minimumCover(palette))

    /** True when the system's high contrast text is on: a picture is then not shown, only the plain surface. */
    fun solid(context: Context): Boolean =
        runCatching { Settings.Secure.getInt(context.contentResolver, "high_text_contrast_enabled", 0) == 1 }.getOrDefault(false)
}
