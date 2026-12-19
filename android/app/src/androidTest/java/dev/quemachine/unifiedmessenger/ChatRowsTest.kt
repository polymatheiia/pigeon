package dev.quemachine.unifiedmessenger

import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a chat list row says, as plain data: the screens only draw it. */
class ChatRowsTest {
    private fun chat(network: String, id: String, name: String = id, unread: Boolean = false, muted: Boolean = false,
        request: Boolean = false, pinned: Boolean = false, snoozedUntil: Long = 0, woken: Boolean = false) =
        Chat(ChatKey(network, id), name, "", 1000, unread = unread, muted = muted, request = request,
            pinned = pinned, snoozedUntilMS = snoozedUntil, woken = woken)

    private fun row(vararg members: Chat, unread: Boolean = members.any { it.unread }, muted: Boolean = false, request: Boolean = false) =
        PersonRow(0, members.first().name, "", 1000, unread, muted, request, members.first().key, members.toList())

    private val labels = mapOf("messenger" to "Messenger", "telegram" to "Telegram", "whatsapp1" to "WhatsApp 1")
    private val palette = (PaletteGenerator.generate(PaletteGenerator.DEFAULT_ACCENT, false) as PaletteResult.Ok).palette

    @Test
    fun aQuietRowHasNoBadge() {
        assertEquals(emptyList<BadgeKind>(), ChatRows.badges(row(chat("messenger", "a"))).map { it.kind })
    }

    @Test
    fun everyStateHasABadgeWithWordsNotOnlyAColour() {
        val r = row(chat("messenger", "a", unread = true, pinned = true, snoozedUntil = 99), muted = true, request = true)
        val badges = ChatRows.badges(r)
        assertEquals(listOf(BadgeKind.UNREAD, BadgeKind.MUTED, BadgeKind.PINNED, BadgeKind.SNOOZED, BadgeKind.REQUEST), badges.map { it.kind })
        assertEquals(listOf("Unread", "Muted", "Pinned", "Snoozed", "Request"), badges.map { it.text })
        assertTrue(badges.all { it.text.isNotBlank() })
    }

    @Test
    fun aWokenRowIsNotSnoozed() {
        val r = row(chat("messenger", "a", snoozedUntil = 99, woken = true))
        assertFalse(ChatRows.badges(r).any { it.kind == BadgeKind.SNOOZED })
    }

    @Test
    fun theNetworkLineKeepsItsWordsAndTheStatus() {
        assertEquals("Messenger", ChatRows.networkText(row(chat("messenger", "a")), labels, hour24 = true))
        assertEquals("Messenger, pinned", ChatRows.networkText(row(chat("messenger", "a", pinned = true)), labels, hour24 = true))
        assertEquals("Messenger, Telegram", ChatRows.networkText(row(chat("messenger", "a"), chat("telegram", "b"), chat("messenger", "c")), labels, hour24 = true))
        assertEquals("Messenger, reminder", ChatRows.networkText(row(chat("messenger", "a", woken = true, snoozedUntil = 5)), labels, hour24 = true))
        assertTrue(ChatRows.networkText(row(chat("messenger", "a", snoozedUntil = 5)), labels, Locale.US, TimeZone.getTimeZone("UTC"), hour24 = true)
            .startsWith("Messenger, snoozed until "))
    }

    @Test
    fun aMarkIsAlwaysALetterAndANameAndAColourOnlyWhenOn() {
        val r = row(chat("messenger", "a"), chat("telegram", "b"), chat("whatsapp1", "c"), chat("messenger", "d"))
        val off = ChatRows.marks(r, labels, palette, coloursOn = false)
        assertEquals(listOf("M", "T", "W"), off.map { it.letter })
        assertEquals(listOf("Messenger", "Telegram", "WhatsApp 1"), off.map { it.label })
        assertTrue(off.all { it.colour == null })
        val on = ChatRows.marks(r, labels, palette, coloursOn = true)
        assertEquals(listOf(palette.networkMessenger, palette.networkTelegram, palette.networkWhatsapp), on.map { it.colour })
        assertEquals("a network the app has no colour for stays plain", null,
            ChatRows.marks(row(chat("fake", "a")), mapOf("fake" to "Fake"), palette, true).single().colour)
        assertEquals("F", ChatRows.marks(row(chat("fake", "a")), mapOf("fake" to "Fake"), palette, true).single().letter)
    }

    @Test
    fun archivedChatsDoNotMarkARow() {
        val r = row(chat("messenger", "a"), chat("telegram", "b").copy(archived = true))
        assertEquals(listOf("Messenger"), ChatRows.marks(r, labels, palette, false).map { it.label })
    }

    @Test
    fun timeIsTheClockToday_theWeekdayThisWeek_theDateBefore() {
        val utc = TimeZone.getTimeZone("UTC")
        val now = 1_700_000_000_000L // Tue 14 Nov 2023 22:13 UTC
        fun at(ms: Long) = ChatRows.time(ms, now, Locale.US, utc, hour24 = true)
        assertEquals("21:05", at(1_699_995_900_000L))
        assertEquals("Sun", at(now - 2 * 86_400_000L))
        assertEquals("1 Nov", at(1_698_800_000_000L))
        assertEquals("", at(0))
    }

    @Test
    fun anOlderYearShowsTheYear() {
        assertEquals("3 Mar 2021", ChatRows.time(1_614_800_000_000L, 1_700_000_000_000L, Locale.US, TimeZone.getTimeZone("UTC"), hour24 = true))
    }

    @Test
    fun remindersThenPinnedThenTheRest_withHeadingsOnlyWhenThereIsMoreThanOne() {
        val woken = row(chat("messenger", "w", woken = true, snoozedUntil = 5))
        val pinned = row(chat("messenger", "p", pinned = true))
        val plain = row(chat("messenger", "x"))
        val items = ChatRows.sections(listOf(woken, pinned, plain), requests = false)
        assertEquals(listOf("Reminders", "w", "Pinned", "p", "Chats", "x"), items.map { it.describe() })
        assertEquals(listOf("x"), ChatRows.sections(listOf(plain), false).map { it.describe() })
        assertEquals(listOf("Pinned", "p"), ChatRows.sections(listOf(pinned), false).map { it.describe() })
        assertEquals(emptyList<String>(), ChatRows.sections(emptyList(), false).map { it.describe() })
    }

    @Test
    fun requestsAreOneSectionWithItsHeading() {
        val a = row(chat("messenger", "r1", request = true), request = true)
        assertEquals(listOf("Message requests", "r1"), ChatRows.sections(listOf(a), requests = true).map { it.describe() })
        assertEquals(emptyList<String>(), ChatRows.sections(emptyList(), requests = true).map { it.describe() })
    }

    @Test
    fun densityScalesTheRowHeightAndPadding() {
        assertEquals(51, ChatRows.scaled(64, Density.COMPACT))
        assertEquals(64, ChatRows.scaled(64, Density.COMFORTABLE))
        assertEquals(80, ChatRows.scaled(64, Density.SPACIOUS))
        assertTrue("a compact row is still a 48 dp target", ChatRows.scaled(64, Density.COMPACT) >= 48)
    }

    private fun ListItem.describe() = when (this) {
        is ListItem.Header -> title
        is ListItem.Row -> row.members.first().key.id
    }
}
