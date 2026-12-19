package dev.quemachine.unifiedmessenger

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Test

/** One way to write a time for the chat list and the thread: the phone's 12 or 24 hours, and one rule for the year. */
class TimesTest {
    private val zone = TimeZone.getTimeZone("UTC")
    private fun at(year: Int, month: Int, day: Int, hour: Int, minute: Int = 0) =
        Calendar.getInstance(zone).apply { clear(); set(year, month, day, hour, minute) }.timeInMillis

    /** ICU may put a narrow no-break space before AM/PM. */
    private fun plain(s: String) = s.replace('\u202f', ' ').replace('\u00a0', ' ')

    private val now = at(2026, Calendar.DECEMBER, 19, 12)

    @Test
    fun theScheduledAndBackupTimesFollowThePhonesHours() {
        val nine = at(2026, Calendar.DECEMBER, 19, 21, 5)
        assertEquals("Sat 19 Dec 21:05", Times.dayClock(nine, zone, Locale.US, hour24 = true))
        assertEquals("Sat 19 Dec 9:05 PM", plain(Times.dayClock(nine, zone, Locale.US, hour24 = false)))
        assertEquals("19 Dec 2026 9:05 PM", plain(Times.dayClock(nine, zone, Locale.US, hour24 = false, year = true)))
    }

    @Test
    fun theThreadClockFollowsThePhonesHours() {
        val nine = at(2026, Calendar.DECEMBER, 19, 21, 5)
        assertEquals("21:05", ThreadRows.clock(nine, zone, Locale.US, hour24 = true))
        assertEquals("9:05 PM", plain(ThreadRows.clock(nine, zone, Locale.US, hour24 = false)))
        assertEquals("9:05 AM", plain(ThreadRows.clock(at(2026, Calendar.DECEMBER, 19, 9, 5), zone, Locale.US, hour24 = false)))
    }

    @Test
    fun theListsClockTodayIsTheSameClock() {
        val nine = at(2026, Calendar.DECEMBER, 19, 21, 5)
        assertEquals(ThreadRows.clock(nine, zone, Locale.US, hour24 = true), ChatRows.time(nine, now, Locale.US, zone, hour24 = true))
        assertEquals(ThreadRows.clock(nine, zone, Locale.US, hour24 = false), ChatRows.time(nine, now, Locale.US, zone, hour24 = false))
    }

    @Test
    fun theYearIsWrittenOnlyForAnotherYear_inTheListAndInTheThread() {
        val thisYear = at(2026, Calendar.MARCH, 3, 8)
        val lastYear = at(2025, Calendar.MARCH, 3, 8)
        assertEquals("3 Mar", ChatRows.time(thisYear, now, Locale.UK, zone, hour24 = true))
        assertEquals("3 Mar 2025", ChatRows.time(lastYear, now, Locale.UK, zone, hour24 = true))
        assertEquals("3 March", ThreadRows.dayLabel(thisYear, now, zone, Locale.UK))
        assertEquals("3 March 2025", ThreadRows.dayLabel(lastYear, now, zone, Locale.UK))
    }

    @Test
    fun theSnoozeEndsAtTheSameClock() {
        val until = at(2026, Calendar.DECEMBER, 19, 21, 5)
        val chat = Chat(ChatKey("messenger", "a"), "Ann", "", 1000, snoozedUntilMS = until)
        val row = PersonRow(0, "Ann", "", 1000, false, false, false, chat.key, listOf(chat))
        assertEquals("Messenger, snoozed until Sat 9:05 PM", plain(ChatRows.networkText(row, mapOf("messenger" to "Messenger"), Locale.US, zone, hour24 = false)))
        assertEquals("Messenger, snoozed until Sat 21:05", ChatRows.networkText(row, mapOf("messenger" to "Messenger"), Locale.US, zone, hour24 = true))
    }
}
