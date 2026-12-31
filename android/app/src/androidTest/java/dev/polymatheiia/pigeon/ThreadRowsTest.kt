package dev.polymatheiia.pigeon

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the thread says about its messages, as plain data: grouping, days, delivery, corners and colours. */
class ThreadRowsTest {
    private val zone = TimeZone.getTimeZone("UTC")
    private val locale = Locale.UK
    private fun at(day: Int, hour: Int, minute: Int = 0) =
        Calendar.getInstance(zone).apply { clear(); set(2026, Calendar.DECEMBER, day, hour, minute) }.timeInMillis

    private fun msg(id: String, from: String, ms: Long, mine: Boolean = false, chat: ChatKey? = null, status: String = "") =
        Message(id, from, "text $id", status, ms, mine, chat = chat)

    private val now = at(19, 12)

    private fun build(vararg m: Message) = ThreadRows.build(m.toList(), now, zone, locale)

    @Test
    fun aRunIsOneSenderCloseInTimeOnOneDay() {
        val rows = build(
            msg("1", "Ann", at(19, 9, 0)), msg("2", "Ann", at(19, 9, 2)), msg("3", "Ann", at(19, 9, 3)),
            msg("4", "Bob", at(19, 9, 4)), msg("5", "Ann", at(19, 9, 50)),
        )
        assertEquals(listOf(false, true, true, false, false), rows.map { it.joinedAbove })
        assertEquals(listOf(true, true, false, false, false), rows.map { it.joinedBelow })
    }

    @Test
    fun theSenderIsNamedOnTheFirstBubbleOfARunOfOthers() {
        val rows = build(msg("1", "Ann", at(19, 9)), msg("2", "Ann", at(19, 9, 1)), msg("3", "me", at(19, 9, 2), mine = true), msg("4", "Ann", at(19, 9, 3)))
        assertEquals(listOf(true, false, false, true), rows.map { it.showSender })
    }

    @Test
    fun ownMessagesJoinWhateverTheNameSaysButChatsAndDaysBreakARun() {
        val a = ChatKey("messenger", "a")
        val b = ChatKey("telegram", "b")
        val rows = build(
            msg("1", "me", at(18, 23, 59), mine = true), msg("2", "me", at(19, 0, 1), mine = true),
            msg("3", "me", at(19, 0, 2), mine = true, chat = a), msg("4", "me", at(19, 0, 3), mine = true, chat = b),
        )
        assertEquals(listOf(false, false, false, false), rows.map { it.joinedAbove })
        assertEquals(listOf(false, true, true), build(msg("1", "me", at(19, 1), true), msg("2", "me", at(19, 1, 1), true), msg("3", "me", at(19, 1, 2), true)).map { it.joinedAbove })
    }

    @Test
    fun aDayHeadingComesBeforeTheFirstMessageOfEachDay() {
        val rows = build(msg("1", "Ann", at(17, 10)), msg("2", "Ann", at(17, 11)), msg("3", "Ann", at(18, 10)), msg("4", "Ann", at(19, 10)))
        assertEquals(listOf("Thursday", null, "Yesterday", "Today"), rows.map { it.day })
    }

    @Test
    fun dayLabelsGoFromWordsToDates() {
        assertEquals("Today", ThreadRows.dayLabel(at(19, 1), now, zone, locale))
        assertEquals("Yesterday", ThreadRows.dayLabel(at(18, 23), now, zone, locale))
        assertEquals("Sunday", ThreadRows.dayLabel(at(13, 8), now, zone, locale))
        assertEquals("12 December", ThreadRows.dayLabel(at(12, 8), now, zone, locale))
        val last = Calendar.getInstance(zone).apply { clear(); set(2025, Calendar.MARCH, 3, 8, 0) }.timeInMillis
        assertEquals("3 March 2025", ThreadRows.dayLabel(last, now, zone, locale))
    }

    @Test
    fun dayLabelsAreAllInThePhonesLanguageAndStartWithACapital() {
        val polish = Locale.forLanguageTag("pl-PL")
        assertEquals("Dzisiaj", ThreadRows.dayLabel(at(19, 1), now, zone, polish))
        assertEquals("Wczoraj", ThreadRows.dayLabel(at(18, 23), now, zone, polish))
        assertEquals("Niedziela", ThreadRows.dayLabel(at(13, 8), now, zone, polish))
    }

    @Test
    fun theClockHasTwoDigitsSoTabularFiguresLineUp() {
        assertEquals("09:05", ThreadRows.clock(at(19, 9, 5), zone, locale, hour24 = true))
    }

    @Test
    fun deliveryIsAWordAndAnIconNeverOnlyAColour() {
        for (status in listOf("sent", "pending", "failed", "unknown", "something else")) {
            val d = ThreadRows.delivery(status)
            assertTrue(status, d.word.isNotBlank())
            assertTrue(status, d.icon != DeliveryIcon.NONE)
        }
        assertEquals(setOf(DeliveryIcon.SENT, DeliveryIcon.SENDING, DeliveryIcon.FAILED, DeliveryIcon.UNKNOWN),
            listOf("sent", "pending", "failed", "unknown").map { ThreadRows.delivery(it).icon }.toSet())
        assertEquals("", ThreadRows.delivery("").word)
        assertEquals(DeliveryIcon.NONE, ThreadRows.delivery("").icon)
    }

    @Test
    fun theStatusLineKeepsTheWordsTheOldScreenSaid() {
        assertEquals("sent", ThreadRows.statusLine(msg("1", "me", 1, true, status = "sent")))
        assertEquals("sent \u00b7 edited", ThreadRows.statusLine(msg("1", "me", 1, true, status = "sent").copy(edited = true)))
        assertEquals("sent", ThreadRows.statusLine(msg("1", "me", 1, true, status = "sent").copy(edited = true, unsent = true)))
        assertEquals("", ThreadRows.statusLine(msg("1", "Ann", 1)))
        // A message still being downloaded is not being sent.
        assertEquals("", ThreadRows.statusLine(msg("1", "Ann", 1, status = "pending")))
    }

    @Test
    fun cornersAreSmallWhereBubblesJoinAndTheTailIsOnTheLast() {
        // Own: the end side joins. A single one has a tail at the bottom end.
        assertEquals(Corners(16f, 16f, 2f, 16f), ThreadRows.corners(true, false, false, 16))
        assertEquals(Corners(16f, 4f, 4f, 16f), ThreadRows.corners(true, true, true, 16))
        assertEquals(Corners(16f, 16f, 4f, 16f), ThreadRows.corners(true, false, true, 16))
        // Others: the start side.
        assertEquals(Corners(16f, 16f, 16f, 2f), ThreadRows.corners(false, false, false, 16))
        assertEquals(Corners(4f, 16f, 16f, 4f), ThreadRows.corners(false, true, true, 16))
    }

    @Test
    fun cornersNeverExceedTheOwnersRadius() {
        assertEquals(Corners(0f, 0f, 0f, 0f), ThreadRows.corners(true, true, true, 0))
        val c = ThreadRows.corners(false, true, true, 3)
        assertEquals(3f, c.topStart, 0f)
        assertEquals(3f, c.bottomStart, 0f)
    }

    @Test
    fun aSenderNameIsReadableOnTheBubbleAndTheBackgroundInBothThemesAndAtTheAccentsExtremes() {
        val accents = ACCENT_PRESETS.map { it.second } + listOf(0xFFFFFF00.toInt(), 0xFF808080.toInt(), 0xFF0000FF.toInt())
        for (accent in accents) for (dark in listOf(false, true)) {
            val palette = ((PaletteGenerator.generate(accent, dark) as? PaletteResult.Ok) ?: continue).palette
            for (name in listOf("Ann", "Bob", "Chiara", "", "Zoë", "x".repeat(40))) {
                val c = ThreadRows.senderColour(name, palette, palette.bubbleIn, palette.surface)
                assertTrue("$name ${colourText(accent)} dark=$dark", PaletteGenerator.contrast(c, palette.bubbleIn) >= PaletteGenerator.TEXT)
                assertTrue(PaletteGenerator.contrast(c, palette.surface) >= PaletteGenerator.TEXT)
            }
        }
    }

    @Test
    fun withNetworkColoursOffASenderIsNotColouredAsANetwork() {
        val palette = (PaletteGenerator.generate(PaletteGenerator.DEFAULT_ACCENT, false) as PaletteResult.Ok).palette
        val network = setOf(palette.networkMessenger, palette.networkTelegram, palette.networkInstagram, palette.networkWhatsapp, palette.networkMatrix, palette.networkSignal, palette.networkSimplex, palette.networkSms) - palette.accent
        for (name in listOf("Ann", "Bob", "Chiara", "Dan", "Eve", "Frank", "Gil")) {
            val c = ThreadRows.senderColour(name, palette, palette.bubbleIn, palette.surface, networkColours = false)
            assertTrue("$name is in a network's colour", c !in network)
            assertTrue(PaletteGenerator.contrast(c, palette.bubbleIn) >= PaletteGenerator.TEXT)
        }
    }

    @Test
    fun aSendersColourDoesNotJumpWhenAnotherColourStopsFitting() {
        val palette = (PaletteGenerator.generate(PaletteGenerator.DEFAULT_ACCENT, false) as PaletteResult.Ok).palette
        // A name is hashed over the whole set: what the background rules out changes the colour only of those it rules out.
        val onSurface = ThreadRows.senderColour("Chiara", palette, palette.bubbleIn, palette.surface)
        val onOther = ThreadRows.senderColour("Chiara", palette, palette.bubbleIn, palette.surfaceContainer)
        val all = listOf(palette.accent, palette.networkMessenger, palette.networkTelegram, palette.networkInstagram, palette.networkWhatsapp, palette.networkMatrix, palette.networkSignal, palette.networkSimplex, palette.networkSms)
        val own = all[Math.floorMod("Chiara".hashCode(), all.size)]
        val fits = { c: Int, bg: Int -> PaletteGenerator.contrast(c, palette.bubbleIn) >= PaletteGenerator.TEXT && PaletteGenerator.contrast(c, bg) >= PaletteGenerator.TEXT }
        if (fits(own, palette.surface)) assertEquals(own, onSurface)
        if (fits(own, palette.surfaceContainer)) assertEquals(own, onOther)
    }

    @Test
    fun aSenderNameThatNothingFitsFallsBackToTheTextColour() {
        val palette = (PaletteGenerator.generate(PaletteGenerator.DEFAULT_ACCENT, false) as PaletteResult.Ok).palette
        // A bubble no accent or network colour reads on.
        val c = ThreadRows.senderColour("Ann", palette, palette.accent, palette.accent)
        assertEquals(palette.onBubbleIn, c)
    }

    @Test
    fun theSameNameKeepsItsColour() {
        val palette = (PaletteGenerator.generate(PaletteGenerator.DEFAULT_ACCENT, true) as PaletteResult.Ok).palette
        assertEquals(ThreadRows.senderColour("Ann", palette, palette.bubbleIn, null), ThreadRows.senderColour("Ann", palette, palette.bubbleIn, null))
    }

    @Test
    fun metaTextReadsOnBothBubblesAtEveryAccent() {
        val accents = ACCENT_PRESETS.map { it.second } + listOf(0xFFFFFF00.toInt(), 0xFF808080.toInt(), 0xFF0000FF.toInt(), 0xFFFF0000.toInt())
        for (accent in accents) for (dark in listOf(false, true)) {
            val p = ((PaletteGenerator.generate(accent, dark) as? PaletteResult.Ok) ?: continue).palette
            for ((bubble, on) in listOf(p.bubbleIn to p.onBubbleIn, p.bubbleOut to p.onBubbleOut)) {
                val meta = ThreadRows.metaColour(p, bubble, on)
                assertTrue("${colourText(accent)} dark=$dark", PaletteGenerator.contrast(meta, bubble) >= PaletteGenerator.TEXT)
                assertTrue(PaletteGenerator.contrast(on, bubble) >= PaletteGenerator.TEXT)
            }
        }
    }

    private val settings get() = AppSettings(context)
    private fun palette(dark: Boolean = false) = LookChoices.resolved(settings, dark)

    @Test
    fun theBackgroundIsThePlainSurfaceUntilTheOwnerChoosesOne() {
        settings.clear()
        assertEquals(ThreadBackground.Plain(palette().surface), ThreadBackground.of(settings, palette(), false, false, false))
    }

    @Test
    fun aChosenColourIsUsedAndKeepsTextReadable() {
        settings.clear()
        settings.backgroundKind = BackgroundKind.COLOUR
        settings.backgroundColour = 2
        for (dark in listOf(false, true)) {
            val p = palette(dark)
            val plan = ThreadBackground.of(settings, p, dark, false, false) as ThreadBackground.Plain
            assertEquals(Backgrounds.colour(2, dark, p) ?: p.surface, plan.colour)
            assertTrue(PaletteGenerator.contrast(p.onSurface, plan.colour) >= PaletteGenerator.TEXT)
            assertTrue(PaletteGenerator.contrast(p.muted, plan.colour) >= PaletteGenerator.TEXT)
        }
        settings.clear()
    }

    @Test
    fun aPictureIsCoveredAtLeastAsMuchAsTheTextNeeds() {
        settings.clear()
        settings.backgroundKind = BackgroundKind.PICTURE
        settings.dimPercent = 0
        val plan = ThreadBackground.of(settings, palette(), false, false, true) as ThreadBackground.Picture
        assertTrue(plan.cover >= Backgrounds.minimumCover(palette()))
        settings.clear()
    }

    @Test
    fun aMissingPictureOrHighContrastTextGivesTheSolidSurface() {
        settings.clear()
        settings.backgroundKind = BackgroundKind.PICTURE
        assertEquals(ThreadBackground.Plain(palette().surface), ThreadBackground.of(settings, palette(), false, false, false))
        assertEquals(ThreadBackground.Plain(palette().surface), ThreadBackground.of(settings, palette(), false, true, true))
        settings.clear()
    }

    @Test
    fun noMessageIsLeftWithoutARow() {
        assertEquals(0, build().size)
        assertEquals("Today", build(msg("1", "Ann", at(19, 9))).single().day)
        assertFalse(build(msg("1", "Ann", at(19, 9))).single().joinedAbove)
    }
}
