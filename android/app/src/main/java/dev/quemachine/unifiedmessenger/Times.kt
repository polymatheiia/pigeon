package dev.quemachine.unifiedmessenger

import android.content.Context
import android.text.format.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * How a time is written, once, for the chat list and the thread: the clock as the phone's 12 or 24 hours, the day
 * count, and the rule that a year is written only for another year. The pure functions take the hours as a flag so a
 * test can say which; a screen asks [hour24] of its context.
 */
object Times {
    /** Whether the phone writes the clock in 24 hours. */
    fun hour24(context: Context): Boolean = DateFormat.is24HourFormat(context)

    private fun format(pattern: String, ms: Long, zone: TimeZone, locale: Locale) =
        SimpleDateFormat(pattern, locale).apply { timeZone = zone }.format(Date(ms))

    /** "21:05", or "9:05 PM" as the locale writes it. */
    fun clock(ms: Long, zone: TimeZone = TimeZone.getDefault(), locale: Locale = Locale.getDefault(), hour24: Boolean = true): String =
        format(if (hour24) "HH:mm" else DateFormat.getBestDateTimePattern(locale, "hm"), ms, zone, locale)

    /** The weekday and the clock: "Sat 21:05". */
    fun weekdayClock(ms: Long, zone: TimeZone, locale: Locale, hour24: Boolean) = format("EEE", ms, zone, locale) + " " + clock(ms, zone, locale, hour24)

    /** The weekday, the day and the clock: "Sat 19 Dec 21:05", or with [year] "19 Dec 2026 21:05" (no weekday). */
    fun dayClock(ms: Long, zone: TimeZone, locale: Locale, hour24: Boolean, year: Boolean = false) =
        format(if (year) "d MMM yyyy" else "EEE d MMM", ms, zone, locale) + " " + clock(ms, zone, locale, hour24)

    private fun dayStart(t: Long, zone: TimeZone) = Calendar.getInstance(zone).apply {
        timeInMillis = t
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }

    fun sameDay(a: Long, b: Long, zone: TimeZone) = dayStart(a, zone).timeInMillis == dayStart(b, zone).timeInMillis

    /** How many calendar days [ms] is before [now]; 0 for today, negative for the future. */
    fun daysAgo(ms: Long, now: Long, zone: TimeZone): Long =
        Math.round((dayStart(now, zone).timeInMillis - dayStart(ms, zone).timeInMillis) / 86_400_000.0)

    /** The date as "3 Mar" or "3 March" ([full]), with the year only when it is not this year's. */
    fun date(ms: Long, now: Long, zone: TimeZone, locale: Locale, full: Boolean): String {
        val month = if (full) "MMMM" else "MMM"
        val sameYear = dayStart(ms, zone).get(Calendar.YEAR) == dayStart(now, zone).get(Calendar.YEAR)
        return format(if (sameYear) "d $month" else "d $month yyyy", ms, zone, locale)
    }

    /** The weekday, as the short "Sat" or the whole word. */
    fun weekday(ms: Long, zone: TimeZone, locale: Locale, full: Boolean) = format(if (full) "EEEE" else "EEE", ms, zone, locale)
}
