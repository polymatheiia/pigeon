package dev.polymatheiia.pigeon

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class LookChoicesTest {
    @Before @After
    fun clear() = AppSettings(context).clear()

    @Test
    fun anAcceptableAccentGivesBothPalettes() {
        val ok = LookChoices.checkAccent(PaletteGenerator.DEFAULT_ACCENT) as AccentCheck.Ok
        assertEquals(PaletteGenerator.DEFAULT_ACCENT, ok.light.accent)
        // the dark theme lightens it to stay readable, and says so
        assertTrue(ok.adjusted)
        assertTrue(PaletteGenerator.contrast(ok.dark.accent, ok.dark.surface) >= 4.5)
    }

    @Test
    fun anAccentEitherThemeRefusesIsRefusedWithTheReasonAndWhichTheme() {
        val white = LookChoices.checkAccent(0xFFFFFFFF.toInt()) as AccentCheck.Refused
        assertTrue(white.reason, white.reason.contains("light theme"))
        val black = LookChoices.checkAccent(0xFF000000.toInt()) as AccentCheck.Refused
        assertTrue(black.reason, black.reason.contains("dark theme"))
    }

    @Test
    fun everyNetworkHasATextMark() {
        for (kind in NetworkKind.entries) assertTrue(kind.id, !LookChoices.MARKS[kind.id].isNullOrEmpty())
        val marks = NetworkKind.entries.map { LookChoices.markLetter(it.id, it.label) }
        assertEquals("two networks share a mark: $marks", marks.size, marks.toSet().size)
    }

    @Test
    fun everyNetworkHasAColourOfItsOwnThatTheOwnerCanChange() {
        assertEquals(NetworkKind.entries.map { it.id }.toSet(), AppSettings.NETWORKS.toSet())
        val s = AppSettings(context).apply { networkColours = true }
        for (dark in listOf(false, true)) {
            val palette = LookChoices.resolved(s, dark)
            val colours = NetworkKind.entries.map { ChatRows.colourOf(Accounts.slots(it).first(), palette)!! }
            assertEquals(colours.size, colours.toSet().size)
            for (colour in colours) {
                assertNotEquals(palette.accent, colour)
                assertTrue(PaletteGenerator.contrast(colour, palette.surface) >= 4.5)
            }
        }
        for (kind in NetworkKind.entries) {
            s.clear()
            s.networkColours = true
            val before = ChatRows.colourOf(Accounts.slots(kind).first(), LookChoices.resolved(s, false))!!
            s.setNetworkColour(kind.id, 0xFF5D4037.toInt())
            assertNotEquals(kind.id, before, ChatRows.colourOf(Accounts.slots(kind).first(), LookChoices.resolved(s, false))!!)
        }
    }

    @Test
    fun aNetworkColourIsAdjustedOrRefusedInBothThemes() {
        val accent = PaletteGenerator.DEFAULT_ACCENT
        val ok = LookChoices.checkNetwork("telegram", 0xFF1D668B.toInt(), accent) as NetworkCheck.Ok
        assertEquals(0xFF1D668B.toInt(), ok.light)
        assertTrue(ok.dark != ok.light)
        assertTrue(LookChoices.checkNetwork("telegram", 0xFFFFFFFF.toInt(), accent) is NetworkCheck.Refused)
        assertTrue(LookChoices.checkNetwork("telegram", 0xFF000000.toInt(), accent) is NetworkCheck.Refused)
        val mid = LookChoices.checkNetwork("instagram", 0xFFE0A000.toInt(), accent)
        assertTrue(mid is NetworkCheck.Ok && mid.adjusted)
    }

    @Test
    fun theResolvedPaletteUsesNetworkColoursOnlyWhenOnAndKeepsContrast() {
        val s = AppSettings(context)
        s.setNetworkColour("telegram", 0xFF1D8B3A.toInt())
        val off = LookChoices.resolved(s, false)
        assertEquals(LookChoices.palette(s, false).networkTelegram, off.networkTelegram)
        s.networkColours = true
        for (dark in listOf(false, true)) {
            val on = LookChoices.resolved(s, dark)
            assertTrue(PaletteGenerator.contrast(on.networkTelegram, on.surface) >= 4.5)
        }
        assertNotEquals(LookChoices.palette(s, false).networkTelegram, LookChoices.resolved(s, false).networkTelegram)
        // a refused colour never reaches the screens
        s.setNetworkColour("telegram", 0xFFFFFFFF.toInt())
        assertEquals(LookChoices.palette(s, false).networkTelegram, LookChoices.resolved(s, false).networkTelegram)
    }

    /** A Matrix account has a colour of its own, as each network does, and the owner can change it. */
    @Test
    fun matrixHasItsOwnColour() {
        val s = AppSettings(context).apply { clear(); networkColours = true }
        try {
            val own = LookChoices.resolved(s, false)
            assertEquals(own.networkMatrix, ChatRows.colourOf("matrix2", own))
            assertNotEquals(own.accent, own.networkMatrix)
            assertEquals("X", LookChoices.markLetter("matrix2", "Matrix 2"))
            s.setNetworkColour("matrix", 0xFF1D8B3A.toInt())
            assertNotEquals(own.networkMatrix, LookChoices.resolved(s, false).networkMatrix)
        } finally {
            s.clear()
        }
    }

    @Test
    fun theSameSettingsGiveThePaletteWithoutMakingItAgain() {
        val settings = AppSettings(context).apply { clear(); networkColours = true; setNetworkColour("telegram", 0xFFE0A000.toInt()) }
        try {
            val first = LookChoices.resolved(settings, false)
            val made = LookChoices.computations.get()
            repeat(200) { assertEquals(first, LookChoices.resolved(settings, false)) }
            assertEquals("a row does not make the palette again", made, LookChoices.computations.get())
            // Another choice, or the other theme, is another palette.
            settings.accent = 0xFF0F766E.toInt()
            assertTrue(LookChoices.resolved(settings, false) != first)
            assertEquals(false, LookChoices.resolved(settings, true) == LookChoices.resolved(settings, false))
        } finally {
            settings.clear()
        }
    }

    @Test
    fun aNetworksLetterIsOwnForTheKnownOnesWAndTheFirstLetterOtherwise() {
        assertEquals("W", LookChoices.markLetter("whatsapp2", "WhatsApp 2 +48"))
        assertEquals("S", LookChoices.markLetter("signal", "signal"))
        assertEquals(LookChoices.MARKS["telegram"], LookChoices.markLetter("telegram", "Telegram"))
    }
}
