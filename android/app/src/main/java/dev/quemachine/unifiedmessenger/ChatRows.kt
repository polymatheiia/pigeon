package dev.quemachine.unifiedmessenger

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

enum class BadgeKind { UNREAD, MUTED, PINNED, SNOOZED, REQUEST, INFO }

/** A state of a row, said in words: the badge is never only a colour or a shape. */
class Badge(val kind: BadgeKind, val text: String)

/** One network a row is on: its letter and name always, its colour only when the owner switched network colours on. */
class NetworkMark(val network: String, val label: String, val letter: String, val colour: Int?)

sealed interface ListItem {
    class Header(val title: String) : ListItem
    class Row(val row: PersonRow) : ListItem
}

/** What a chat list row says, as plain data. The adapter only draws it. */
object ChatRows {
    fun badges(row: PersonRow): List<Badge> = buildList {
        if (row.unread) add(Badge(BadgeKind.UNREAD, "Unread"))
        if (row.muted) add(Badge(BadgeKind.MUTED, "Muted"))
        if (row.pinned) add(Badge(BadgeKind.PINNED, "Pinned"))
        if (row.snoozed) add(Badge(BadgeKind.SNOOZED, "Snoozed"))
        if (row.request) add(Badge(BadgeKind.REQUEST, "Request"))
    }

    /** The networks of the row, each once, in the order of its chats. */
    private fun networks(row: PersonRow) = row.shown.map { it.key.network }.distinct()

    fun networkText(row: PersonRow, labels: Map<String, String>, locale: Locale = Locale.getDefault(), zone: TimeZone = TimeZone.getDefault()): String {
        val until = row.members.filter { it.snoozed }.maxOfOrNull { it.snoozedUntilMS } ?: 0L
        return networks(row).joinToString(", ") { labels[it] ?: networkLabel(it) } + when {
            row.snoozed -> ", snoozed until " + SimpleDateFormat("EEE HH:mm", locale).apply { timeZone = zone }.format(Date(until))
            row.woken -> ", reminder"
            row.pinned -> ", pinned"
            else -> ""
        }
    }

    fun colourOf(network: String, palette: Palette): Int? = when (network) {
        "messenger" -> palette.networkMessenger
        "telegram" -> palette.networkTelegram
        "instagram" -> palette.networkInstagram
        else -> if (network.startsWith("whatsapp")) palette.networkWhatsapp else null
    }

    /** What a search result is, in words: a chat or a message, a group, from you. */
    fun hitBadges(hit: SearchHit): List<Badge> = buildList {
        add(Badge(BadgeKind.INFO, if (hit.isChat) "Chat" else "Message"))
        if (hit.isGroup) add(Badge(BadgeKind.INFO, "Group"))
        if (!hit.isChat && hit.fromMe) add(Badge(BadgeKind.INFO, "From you"))
    }

    fun hitMarks(hit: SearchHit, labels: Map<String, String>, palette: Palette, coloursOn: Boolean): List<NetworkMark> {
        val network = hit.key.network
        val label = labels[network] ?: networkLabel(network)
        val letter = LookChoices.MARKS[network] ?: if (network.startsWith("whatsapp")) "W" else label.take(1).uppercase()
        return listOf(NetworkMark(network, label, letter, if (coloursOn) colourOf(network, palette) else null))
    }

    fun marks(row: PersonRow, labels: Map<String, String>, palette: Palette, coloursOn: Boolean): List<NetworkMark> =
        networks(row).map { network ->
            val label = labels[network] ?: networkLabel(network)
            val letter = LookChoices.MARKS[network] ?: if (network.startsWith("whatsapp")) "W" else label.take(1).uppercase()
            NetworkMark(network, label, letter, if (coloursOn) colourOf(network, palette) else null)
        }

    /** The clock for today, the weekday for the last six days, the date before that (with the year if it is another one). */
    fun time(ms: Long, now: Long, locale: Locale = Locale.getDefault(), zone: TimeZone = TimeZone.getDefault()): String {
        if (ms <= 0) return ""
        fun day(t: Long) = Calendar.getInstance(zone).apply { timeInMillis = t; set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        val then = day(ms)
        val today = day(now)
        val days = Math.round((today.timeInMillis - then.timeInMillis) / 86_400_000.0)
        val pattern = when {
            days <= 0 -> "HH:mm"
            days < 7 -> "EEE"
            then.get(Calendar.YEAR) == today.get(Calendar.YEAR) -> "d MMM"
            else -> "d MMM yyyy"
        }
        return SimpleDateFormat(pattern, locale).apply { timeZone = zone }.format(Date(ms))
    }

    /**
     * Reminders (a snooze that ended) first, then pinned, then the rest, in the order the engine gave. A heading
     * only where there is more than one section; the requests have their own.
     */
    fun sections(rows: List<PersonRow>, requests: Boolean): List<ListItem> {
        if (rows.isEmpty()) return emptyList()
        if (requests) return listOf<ListItem>(ListItem.Header("Message requests")) + rows.map(ListItem::Row)
        val woken = rows.filter { it.woken }
        val pinned = rows.filter { !it.woken && it.pinned }
        val rest = rows.filter { !it.woken && !it.pinned }
        val groups = listOf("Reminders" to woken, "Pinned" to pinned, "Chats" to rest).filter { it.second.isNotEmpty() }
        val titled = groups.size > 1 || groups.single().first != "Chats"
        return groups.flatMap { (title, list) -> (if (titled) listOf<ListItem>(ListItem.Header(title)) else emptyList()) + list.map(ListItem::Row) }
    }

    /** A size in dp at the list density; a compact row stays above a 48 dp target. */
    fun scaled(dp: Int, density: Density): Int = Math.round(dp * density.percent / 100f)
}
