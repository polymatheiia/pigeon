package dev.polymatheiia.pigeon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The palette keeps its contrast for any accent. The ratio is measured here with its own table and formula, not
 * with the generator's, so a mistake in the generator's maths cannot also hide itself.
 */
class PaletteGeneratorTest {
    /** Linear light for each 8-bit channel value, by the sRGB definition (threshold 0.04045). */
    private val linear = DoubleArray(256) { i ->
        val x = i / 255.0
        if (x <= 0.04045) x / 12.92 else Math.pow((x + 0.055) / 1.055, 2.4)
    }

    private fun lum(c: Int) = 0.2126 * linear[(c ushr 16) and 255] + 0.7152 * linear[(c ushr 8) and 255] + 0.0722 * linear[c and 255]

    private fun ratio(a: Int, b: Int): Double {
        val x = lum(a)
        val y = lum(b)
        return (Math.max(x, y) + 0.05) / (Math.min(x, y) + 0.05)
    }

    private fun checkAll(p: Palette, label: String) {
        val surfaces = listOf(p.surface, p.surfaceContainerLow, p.surfaceContainer, p.surfaceContainerHigh)
        val text = mutableListOf<Triple<String, Int, Int>>()
        for (s in surfaces) {
            text += Triple("onSurface", p.onSurface, s)
            text += Triple("muted", p.muted, s)
            text += Triple("accent", p.accent, s)
            text += Triple("danger", p.danger, s)
            text += Triple("telegram", p.networkTelegram, s)
            text += Triple("messenger", p.networkMessenger, s)
            text += Triple("instagram", p.networkInstagram, s)
            text += Triple("whatsapp", p.networkWhatsapp, s)
            text += Triple("matrix", p.networkMatrix, s)
            text += Triple("signal", p.networkSignal, s)
            text += Triple("simplex", p.networkSimplex, s)
            text += Triple("sms", p.networkSms, s)
        }
        text += Triple("onAccent", p.onAccent, p.accent)
        text += Triple("onAccentContainer", p.onAccentContainer, p.accentContainer)
        text += Triple("accent on its container", p.accent, p.accentContainer)
        // The outgoing bubble is the accent container: a hint or a time in muted text sits on it.
        text += Triple("muted on its container", p.muted, p.accentContainer)
        text += Triple("muted on the outgoing bubble", p.muted, p.bubbleOut)
        text += Triple("telegram on the outgoing bubble", p.networkTelegram, p.bubbleOut)
        text += Triple("onDangerContainer", p.onDangerContainer, p.dangerContainer)
        text += Triple("danger on its container", p.danger, p.dangerContainer)
        text += Triple("onBubbleIn", p.onBubbleIn, p.bubbleIn)
        text += Triple("onBubbleOut", p.onBubbleOut, p.bubbleOut)
        for ((name, fg, bg) in text) {
            val r = ratio(fg, bg)
            assertTrue("$label $name %08x on %08x is %.2f".format(fg, bg, r), r >= 4.5)
        }
        for (s in surfaces) {
            val r = ratio(p.outline, s)
            assertTrue("$label outline on %08x is %.2f".format(s, r), r >= 3.0)
        }
        for ((name, c) in p.tokens()) assertEquals("$label $name is opaque", 0xFF, c ushr 24)
    }

    private fun outcome(accent: Int, dark: Boolean): PaletteResult {
        val result = PaletteGenerator.generate(accent, dark)
        if (result is PaletteResult.Ok) checkAll(result.palette, "%08x %s".format(accent, if (dark) "dark" else "light"))
        else assertTrue((result as PaletteResult.Refused).reason.isNotBlank())
        return result
    }

    private val extremes = listOf(
        "white" to 0xFFFFFFFF.toInt(),
        "black" to 0xFF000000.toInt(),
        "yellow" to 0xFFFFFF00.toInt(),
        "green" to 0xFF00FF00.toInt(),
        "cyan" to 0xFF00FFFF.toInt(),
        "lime" to 0xFF80FF00.toInt(),
        "magenta" to 0xFFFF00FF.toInt(),
        "orange" to 0xFFFF8000.toInt(),
        "blue" to 0xFF0000FF.toInt(),
        "grey" to 0xFF808080.toInt(),
        "default" to PaletteGenerator.DEFAULT_ACCENT,
    )

    @Test
    fun everyExtremeAccentKeepsItsContrastOrIsRefusedInBothThemes() {
        for ((_, accent) in extremes) for (dark in listOf(false, true)) outcome(accent, dark)
    }

    @Test
    fun anAccentThatCannotBeReadIsRefusedNotMadeUnreadable() {
        assertTrue(outcome(0xFFFFFFFF.toInt(), dark = false) is PaletteResult.Refused)
        assertTrue(outcome(0xFF000000.toInt(), dark = true) is PaletteResult.Refused)
        assertTrue((outcome(0xFFFFFFFF.toInt(), dark = false) as PaletteResult.Refused).reason.contains("light"))
    }

    @Test
    fun anAccentThatIsReadableOnlyAfterAdjustingIsAdjustedAndSaysSo() {
        for ((accent, dark) in listOf(0xFFFFFF00.toInt() to false, 0xFF808080.toInt() to false, 0xFF808080.toInt() to true, 0xFF0000FF.toInt() to true)) {
            val r = outcome(accent, dark)
            assertTrue("%08x dark=%s".format(accent, dark), r is PaletteResult.Ok && r.adjusted)
            assertTrue(ratio((r as PaletteResult.Ok).palette.accent, r.palette.surface) >= 4.5)
        }
    }

    @Test
    fun anAccentThatAlreadyPassesIsKeptAsItIs() {
        val white = outcome(0xFFFFFFFF.toInt(), dark = true) as PaletteResult.Ok
        assertFalse(white.adjusted)
        assertEquals(0xFFFFFFFF.toInt(), white.palette.accent)
        val blue = outcome(0xFF0000FF.toInt(), dark = false) as PaletteResult.Ok
        assertFalse(blue.adjusted)
        assertEquals(0xFF0000FF.toInt(), blue.palette.accent)
    }

    @Test
    fun anAdjustedAccentKeepsItsHue() {
        val yellow = (outcome(0xFFFFFF00.toInt(), dark = false) as PaletteResult.Ok).palette.accent
        val r = (yellow ushr 16) and 255
        val g = (yellow ushr 8) and 255
        val b = yellow and 255
        assertTrue("still yellow: %06x".format(yellow and 0xFFFFFF), Math.abs(r - g) <= 2 && b < r)
    }

    @Test
    fun aSweepOfAccentsNeverBreaksTheRules() {
        var refused = 0
        var ok = 0
        for (hue in 0 until 360 step 15) for (sat in listOf(0.0, 0.3, 0.7, 1.0)) for (light in listOf(0.0, 0.15, 0.35, 0.5, 0.65, 0.85, 1.0)) {
            val accent = hsv(hue.toDouble(), sat, light)
            for (dark in listOf(false, true)) {
                if (outcome(accent, dark) is PaletteResult.Ok) ok++ else refused++
            }
        }
        assertTrue("some accents are refused", refused > 0)
        assertTrue("most accents are kept", ok > refused)
    }

    private fun hsv(h: Double, s: Double, v: Double): Int {
        val c = v * s
        val x = c * (1 - Math.abs((h / 60) % 2 - 1))
        val m = v - c
        val (r, g, b) = when {
            h < 60 -> Triple(c, x, 0.0)
            h < 120 -> Triple(x, c, 0.0)
            h < 180 -> Triple(0.0, c, x)
            h < 240 -> Triple(0.0, x, c)
            h < 300 -> Triple(x, 0.0, c)
            else -> Triple(c, 0.0, x)
        }
        fun e(v: Double) = Math.round((v + m) * 255).toInt()
        return (0xFF shl 24) or (e(r) shl 16) or (e(g) shl 8) or e(b)
    }
}
