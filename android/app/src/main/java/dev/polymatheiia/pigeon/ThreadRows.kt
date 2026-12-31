package dev.polymatheiia.pigeon

import android.icu.text.DisplayContext
import android.icu.text.RelativeDateTimeFormatter
import android.icu.util.ULocale
import java.util.Locale
import java.util.TimeZone

/** One message as the thread draws it: what sits above and below it decides its corners and its gaps. */
class MessageRow(
    val message: Message,
    /** The message before it is from the same sender, close in time, on the same day: the bubbles join. */
    val joinedAbove: Boolean,
    val joinedBelow: Boolean,
    /** The day's heading when this is the first message of a day, else null. */
    val day: String?,
    /** Whether the sender's name is shown: the first bubble of a run of someone else's. */
    val showSender: Boolean,
)

/** The marks of a message's delivery. Always a word beside the icon, so it never rests on a colour. */
enum class DeliveryIcon { NONE, SENT, SENDING, FAILED, UNKNOWN }

class Delivery(val word: String, val icon: DeliveryIcon)

/** The four corners of a bubble in dp, by logical side: start is the left in a left-to-right script. */
data class Corners(val topStart: Float, val topEnd: Float, val bottomEnd: Float, val bottomStart: Float)

/** The sizes and words of the thread, as plain data. The adapter only draws them. */
object ThreadRows {
    /** Messages further apart than this do not join into one run. */
    const val RUN_GAP_MS = 5 * 60_000L

    /** The corner a joined bubble keeps on the side it joins, and the corner of the tail, in dp (never above the radius). */
    const val JOINED_DP = 4f
    const val TAIL_DP = 2f

    fun sameDay(a: Long, b: Long, zone: TimeZone = TimeZone.getDefault()) = Times.sameDay(a, b, zone)

    /** Messages that belong to one run (a notice belongs to none): the same side, the same sender, the same chat, the same day and not far apart. */
    private fun joins(a: Message, b: Message, zone: TimeZone) =
        a.notice == "" && b.notice == "" && a.fromMe == b.fromMe && (a.fromMe || a.senderName == b.senderName) && a.chat == b.chat &&
            b.timestampMS - a.timestampMS in 0..RUN_GAP_MS && sameDay(a.timestampMS, b.timestampMS, zone)

    fun build(messages: List<Message>, now: Long, zone: TimeZone = TimeZone.getDefault(), locale: Locale = Locale.getDefault()): List<MessageRow> =
        messages.mapIndexed { i, m ->
            val before = messages.getOrNull(i - 1)
            val after = messages.getOrNull(i + 1)
            val above = before != null && joins(before, m, zone)
            MessageRow(
                m,
                joinedAbove = above,
                joinedBelow = after != null && joins(m, after, zone),
                day = if (before == null || !sameDay(before.timestampMS, m.timestampMS, zone)) dayLabel(m.timestampMS, now, zone, locale) else null,
                showSender = !m.fromMe && !above && m.notice == "",
            )
        }

    /**
     * "Today", "Yesterday", the weekday for the last six days, then the date (with the year if it is another one), all in
     * [locale]'s language so one thread never mixes two, and with a capital as a heading on its own.
     */
    fun dayLabel(ms: Long, now: Long, zone: TimeZone = TimeZone.getDefault(), locale: Locale = Locale.getDefault()): String {
        fun relative(direction: RelativeDateTimeFormatter.Direction) = RelativeDateTimeFormatter
            .getInstance(ULocale.forLocale(locale), null, RelativeDateTimeFormatter.Style.LONG, DisplayContext.CAPITALIZATION_FOR_STANDALONE)
            .format(direction, RelativeDateTimeFormatter.AbsoluteUnit.DAY)
        val text = when (Times.daysAgo(ms, now, zone)) {
            0L -> relative(RelativeDateTimeFormatter.Direction.THIS)
            1L -> relative(RelativeDateTimeFormatter.Direction.LAST)
            in 2..6 -> Times.weekday(ms, zone, locale, full = true)
            else -> Times.date(ms, now, zone, locale, full = true)
        }
        return text.replaceFirstChar { it.titlecase(locale) }
    }

    /** The time of a message, as the phone writes the clock. */
    fun clock(ms: Long, zone: TimeZone = TimeZone.getDefault(), locale: Locale = Locale.getDefault(), hour24: Boolean): String =
        Times.clock(ms, zone, locale, hour24)

    /** What a message's status says in words, and the icon that goes with the word. Incoming messages have none. */
    fun delivery(status: String): Delivery = when (status) {
        "" -> Delivery("", DeliveryIcon.NONE)
        "sent" -> Delivery("sent", DeliveryIcon.SENT)
        "delivered" -> Delivery("delivered", DeliveryIcon.SENT)
        "pending", "sending" -> Delivery("sending", DeliveryIcon.SENDING)
        "failed" -> Delivery("failed", DeliveryIcon.FAILED)
        "unknown" -> Delivery("unknown", DeliveryIcon.UNKNOWN)
        else -> Delivery(status, DeliveryIcon.UNKNOWN)
    }

    /** The line under a bubble: the delivery word, then "edited" where the text was changed. */
    fun statusLine(message: Message): String =
        // An incoming message that is pending is being downloaded, not sent.
        listOf(if (!message.fromMe && message.status == "pending") "" else delivery(message.status).word, if (message.edited && !message.unsent) "edited" else "")
            .filter { it.isNotEmpty() }.joinToString(" \u00b7 ")

    /**
     * The corners of a bubble. Own messages sit at the end side, others at the start side; the side that faces a
     * neighbour of the same run keeps a small corner, and the last bubble of a run has a tail corner. Logical
     * sides, so a right-to-left script mirrors them.
     */
    fun corners(fromMe: Boolean, joinedAbove: Boolean, joinedBelow: Boolean, radiusDp: Int): Corners {
        val r = radiusDp.toFloat()
        val joined = minOf(r, JOINED_DP)
        val tail = minOf(r, TAIL_DP)
        val top = if (joinedAbove) joined else r
        val bottom = if (joinedBelow) joined else tail
        return if (fromMe) Corners(topStart = r, topEnd = top, bottomEnd = bottom, bottomStart = r)
        else Corners(topStart = top, topEnd = r, bottomEnd = r, bottomStart = bottom)
    }

    /** The colour for a sender's name: one of the accent and network colours that reads on the bubble and the background. */
    fun senderColour(name: String, palette: Palette, bubble: Int, background: Int?, networkColours: Boolean = true): Int {
        // Without network colours a sender is not coloured as a network: the accent and the two quiet text colours.
        val all = if (networkColours) {
            listOf(palette.accent, palette.networkMessenger, palette.networkTelegram, palette.networkInstagram, palette.networkWhatsapp, palette.networkMatrix, palette.networkSignal, palette.networkSimplex, palette.networkSms)
        } else {
            listOf(palette.accent, palette.muted, palette.onSurface)
        }
        fun fits(c: Int) = PaletteGenerator.contrast(c, bubble) >= PaletteGenerator.TEXT && (background == null || PaletteGenerator.contrast(c, background) >= PaletteGenerator.TEXT)
        // A name starts at its own place in the whole set and takes the next colour that fits: what a background rules out
        // moves only the names that landed on it, and the colour of the others stays.
        val start = Math.floorMod(name.hashCode(), all.size)
        for (step in all.indices) all[(start + step) % all.size].let { if (fits(it)) return it }
        return palette.onBubbleIn
    }

    /** Time, status and network line on a bubble: the muted colour if it reads on the bubble, else the plain text colour. */
    fun metaColour(palette: Palette, bubble: Int, onBubble: Int): Int =
        if (PaletteGenerator.contrast(palette.muted, bubble) >= PaletteGenerator.TEXT) palette.muted else onBubble
}

/** What sits behind the messages. */
sealed interface ThreadBackground {
    data class Plain(val colour: Int) : ThreadBackground

    /** A picture under a layer in the surface colour, [cover] percent strong. */
    data class Picture(val cover: Int) : ThreadBackground

    companion object {
        /**
         * The owner's choice, made safe: a colour that cannot keep the palette's text readable is not used, a picture
         * that is not there, or any picture while the system asks for high contrast text, is the plain surface.
         */
        fun of(settings: AppSettings, palette: Palette, dark: Boolean, solid: Boolean, pictureExists: Boolean): ThreadBackground = when (settings.backgroundKind) {
            BackgroundKind.NONE -> Plain(palette.surface)
            BackgroundKind.COLOUR -> Plain(Backgrounds.colour(settings.backgroundColour, dark, palette) ?: palette.surface)
            BackgroundKind.PICTURE ->
                if (solid || !pictureExists) Plain(palette.surface) else Picture(Backgrounds.cover(settings.dimPercent, palette, solid = false))
        }
    }
}
