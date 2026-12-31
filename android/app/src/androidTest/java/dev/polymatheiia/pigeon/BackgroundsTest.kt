package dev.polymatheiia.pigeon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The ratio is measured here with its own formula, as in PaletteGeneratorTest. */
class BackgroundsTest {
    private val linear = DoubleArray(256) { i ->
        val x = i / 255.0
        if (x <= 0.04045) x / 12.92 else Math.pow((x + 0.055) / 1.055, 2.4)
    }

    private fun lum(c: Int) = 0.2126 * linear[(c ushr 16) and 255] + 0.7152 * linear[(c ushr 8) and 255] + 0.0722 * linear[c and 255]

    private fun ratio(a: Int, b: Int) = (Math.max(lum(a), lum(b)) + 0.05) / (Math.min(lum(a), lum(b)) + 0.05)

    private val accents = listOf(PaletteGenerator.DEFAULT_ACCENT, 0xFFFFD60A.toInt(), 0xFF00FF66.toInt(), 0xFF8A8A8A.toInt(), 0xFFFF0000.toInt(), 0xFF330066.toInt())

    private fun palettes() = accents.flatMap { accent ->
        listOf(false, true).mapNotNull { dark ->
            (PaletteGenerator.generate(accent, dark) as? PaletteResult.Ok)?.let { Triple(it.palette, dark, accent) }
        }
    }

    @Test
    fun everyOfferedColourKeepsEveryTextColourReadable() {
        var offered = 0
        for ((p, dark, accent) in palettes()) {
            for ((_, colour) in Backgrounds.offered(dark, p)) {
                offered++
                for (text in listOf(p.onSurface, p.muted, p.accent, p.danger, p.networkTelegram, p.networkWhatsapp, p.networkMatrix, p.networkSignal, p.networkSimplex, p.networkSms)) {
                    assertTrue("accent ${Integer.toHexString(accent)} dark=$dark", ratio(text, colour) >= 4.5)
                }
            }
        }
        assertTrue("some colours are offered", offered > 20)
    }

    @Test
    fun theDefaultPaletteOffersAllSixInBothThemes() {
        for (dark in listOf(false, true)) {
            val p = (PaletteGenerator.generate(PaletteGenerator.DEFAULT_ACCENT, dark) as PaletteResult.Ok).palette
            assertEquals(Backgrounds.CHOICES.size, Backgrounds.offered(dark, p).size)
        }
    }

    @Test
    fun aPictureOfAnyBrightnessKeepsTheTextReadableAtTheMinimumCover() {
        for ((p, _, _) in palettes()) {
            val min = Backgrounds.minimumCover(p)
            for (pixel in listOf(0xFF000000.toInt(), 0xFFFFFFFF.toInt(), 0xFF808080.toInt())) {
                val c = Backgrounds.covered(pixel, p, min)
                assertTrue(ratio(p.onSurface, c) >= 4.5)
                assertTrue(ratio(p.muted, c) >= 4.5)
            }
        }
    }

    @Test
    fun theCoverIsNeverBelowTheMinimumAndIsSolidWhenAskedForMoreContrast() {
        val p = (PaletteGenerator.generate(PaletteGenerator.DEFAULT_ACCENT, false) as PaletteResult.Ok).palette
        val min = Backgrounds.minimumCover(p)
        assertTrue(min in 1..99)
        assertEquals(min, Backgrounds.cover(0, p, solid = false))
        assertEquals(90, Backgrounds.cover(90, p, solid = false))
        assertEquals(100, Backgrounds.cover(0, p, solid = true))
    }

    @Test
    fun fitMovesAColourInLightnessOrRefusesIt() {
        val p = (PaletteGenerator.generate(PaletteGenerator.DEFAULT_ACCENT, false) as PaletteResult.Ok).palette
        val against = listOf(p.surface, p.surfaceContainerHigh)
        val yellow = PaletteGenerator.fit(0xFFFFEE00.toInt(), false, against, "Telegram")
        assertTrue(yellow is FitResult.Ok && yellow.adjusted && ratio(yellow.colour, p.surface) >= 4.5)
        val white = PaletteGenerator.fit(0xFFFFFFFF.toInt(), false, against, "Telegram")
        assertTrue(white is FitResult.Refused && white.reason.contains("Telegram"))
        val fine = PaletteGenerator.fit(0xFF1D668B.toInt(), false, against, "Telegram")
        assertTrue(fine is FitResult.Ok && !fine.adjusted)
    }
}
