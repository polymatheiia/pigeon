package dev.polymatheiia.pigeon

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** A bubble: as wide as its content, never wider than this share of the row, so the other side stays free. */
class BubbleLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val limit = (MeasureSpec.getSize(widthSpec) * MAX_SHARE).toInt()
        val capped = if (MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED) widthSpec else MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST)
        super.onMeasure(capped, heightSpec)
        inline = false
        val body = findViewById<TextView>(R.id.body) ?: return
        hugWrappedText(body)
        val meta = findViewById<View>(R.id.meta) ?: return
        if (!timeFitsOnTheLastLine(body, meta, capped)) return
        // The time takes the end of the text's last line (as in most messengers) instead of a line of its own.
        val content = measuredWidth - paddingLeft - paddingRight
        val wanted = lastLineWidth(body) + gap + meta.measuredWidth
        setMeasuredDimension(maxOf(content, wanted) + paddingLeft + paddingRight, measuredHeight - meta.measuredHeight)
        inline = true
    }

    private var inline = false
    private val gap get() = resources.getDimensionPixelSize(R.dimen.space_s)

    /**
     * A TextView whose text wraps takes the whole width it was offered, leaving an empty strip beside shorter lines.
     * Narrow it to its widest line and the bubble with it.
     */
    private fun hugWrappedText(body: TextView) {
        val layout = body.layout ?: return
        if (body.visibility == View.GONE || layout.lineCount < 2) return
        val widest = (0 until layout.lineCount).maxOf { layout.getLineMax(it) }
        val tight = kotlin.math.ceil(widest).toInt() + body.paddingLeft + body.paddingRight
        if (tight >= body.measuredWidth) return
        val (wide, height, lines) = Triple(body.measuredWidth, body.measuredHeight, layout.lineCount)
        val anyHeight = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        body.measure(MeasureSpec.makeMeasureSpec(tight, MeasureSpec.EXACTLY), anyHeight)
        // A link or a word longer than a line can break elsewhere in the narrower box and need a line more: then it stays wide.
        if (body.measuredHeight != height || body.layout.lineCount != lines) {
            body.measure(MeasureSpec.makeMeasureSpec(wide, MeasureSpec.EXACTLY), anyHeight)
            return
        }
        val content = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != View.GONE }.maxOf {
            val margins = it.layoutParams as MarginLayoutParams
            it.measuredWidth + margins.leftMargin + margins.rightMargin
        }
        setMeasuredDimension(content + paddingLeft + paddingRight, measuredHeight)
    }

    private fun lastLineWidth(body: TextView): Int =
        kotlin.math.ceil(body.layout.getLineMax(body.layout.lineCount - 1)).toInt() + body.paddingLeft + body.paddingRight

    /** Only text followed straight by the time, in the bubble's own direction, with room for both on the last line. */
    private fun timeFitsOnTheLastLine(body: TextView, meta: View, widthSpec: Int): Boolean {
        val shown = (0 until childCount).map { getChildAt(it) }.filter { it.visibility != View.GONE }
        val at = shown.indexOf(meta)
        if (at != shown.size - 1 || at < 1 || shown[at - 1] !== body) return false
        val layout = body.layout ?: return false
        if (layout.lineCount == 0 || body.text.isEmpty()) return false
        val direction = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) android.text.Layout.DIR_RIGHT_TO_LEFT else android.text.Layout.DIR_LEFT_TO_RIGHT
        if (layout.getParagraphDirection(layout.lineCount - 1) != direction) return false
        val room = if (MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE else MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight
        return lastLineWidth(body) + gap + meta.measuredWidth <= room
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (!inline) return
        val body = findViewById<TextView>(R.id.body)
        val meta = findViewById<View>(R.id.meta)
        val layout = body.layout
        // On the last line's baseline, kept inside the text's own height.
        val baseline = body.top + body.paddingTop + layout.getLineBaseline(layout.lineCount - 1)
        val top = minOf(baseline - meta.baseline.coerceAtLeast(0), body.bottom - meta.measuredHeight)
        val left = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) paddingLeft else width - paddingRight - meta.measuredWidth
        meta.layout(left, top, left + meta.measuredWidth, top + meta.measuredHeight)
    }

    companion object {
        const val MAX_SHARE = 0.85f
    }
}

/** The owner's look as the thread draws it: the palette, the bubble radius, and what sits behind the messages. */
internal class ThreadLook(
    val palette: Palette,
    val dark: Boolean,
    val radiusDp: Int,
    val background: ThreadBackground,
    val networkColours: Boolean,
    val density: Density,
) {
    /** The colour text outside a bubble sits on, for the contrast checks: a plain background, else the surface. */
    val ground: Int get() = (background as? ThreadBackground.Plain)?.colour ?: palette.surface

    companion object {
        fun of(context: Context): ThreadLook {
            val settings = AppSettings(context)
            val look = Look.of(context)
            val dark = look.dark
            val palette = look.palette
            val plan = ThreadBackground.of(settings, palette, dark, Backgrounds.solid(context), BackgroundPicture.exists(context))
            return ThreadLook(palette, dark, settings.bubbleRadiusDp, plan, settings.networkColours, settings.density)
        }
    }
}

internal object Bubbles {
    /** GradientDrawable's order: top-left, top-right, bottom-right, bottom-left, each as x and y, in px. */
    fun radii(c: Corners, density: Float, rtl: Boolean): FloatArray {
        val (tl, tr, br, bl) = if (rtl) listOf(c.topEnd, c.topStart, c.bottomStart, c.bottomEnd) else listOf(c.topStart, c.topEnd, c.bottomEnd, c.bottomStart)
        return floatArrayOf(tl, tl, tr, tr, br, br, bl, bl).map { it * density }.toFloatArray()
    }

    fun shape(fill: Int?, corners: FloatArray, strokeColour: Int? = null, strokePx: Int = 0): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadii = corners
        if (fill != null) setColor(fill) else setColor(0)
        if (strokeColour != null) setStroke(strokePx, strokeColour)
    }

    fun pill(context: Context, fill: Int, strokeColour: Int? = null, strokePx: Int = 0): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = context.resources.getDimension(R.dimen.radius_l)
        setColor(fill)
        if (strokeColour != null) setStroke(strokePx, strokeColour)
    }

    /** The delivery icon for a mark, or null for none. */
    fun icon(context: Context, icon: DeliveryIcon): Drawable? {
        val id = when (icon) {
            DeliveryIcon.NONE -> return null
            DeliveryIcon.SENT -> R.drawable.ic_delivery_sent
            DeliveryIcon.SENDING -> R.drawable.ic_delivery_sending
            DeliveryIcon.FAILED -> R.drawable.ic_delivery_failed
            DeliveryIcon.UNKNOWN -> R.drawable.ic_delivery_unknown
        }
        return context.getDrawable(id)?.mutate()
    }

    /** Paints one message row on the owner's look. [row] is the inflated message layout. */
    fun style(row: View, item: MessageRow, look: ThreadLook, labels: Map<String, String>) {
        val context = row.context
        val p = look.palette
        val message = item.message
        val density = context.resources.displayMetrics.density
        val rtl = context.resources.configuration.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val unsent = message.unsent
        // A line of the app's own looks like the day's heading, not like something a person said.
        val notice = message.notice != ""
        val bubbleFill = if (notice) p.surfaceContainerHigh else if (message.fromMe) p.bubbleOut else p.bubbleIn
        // An unsent message is an outline with no fill: the bubble is gone, only the line that says so stays.
        val ground = if (unsent) look.ground else bubbleFill
        val on = if (unsent || notice) p.onSurface else if (message.fromMe) p.onBubbleOut else p.onBubbleIn
        val meta = if (unsent) p.muted else ThreadRows.metaColour(p, bubbleFill, on)

        val root = row as LinearLayout
        val gap = if (item.joinedAbove) context.resources.getDimensionPixelSize(R.dimen.bubble_gap_joined) else context.resources.getDimensionPixelSize(R.dimen.space_xs)
        root.setPadding(root.paddingLeft, gap, root.paddingRight, if (item.joinedBelow) 0 else context.resources.getDimensionPixelSize(R.dimen.space_xs))

        row.findViewById<TextView>(R.id.day_separator).apply {
            visibility = if (item.day == null) View.GONE else View.VISIBLE
            text = item.day.orEmpty()
            setTextColor(p.onSurface)
            background = pill(context, p.surfaceContainerHigh)
            isAccessibilityHeading = true
        }

        val bubble = row.findViewById<View>(R.id.bubble)
        (bubble.layoutParams as LinearLayout.LayoutParams).gravity =
            if (notice) Gravity.CENTER_HORIZONTAL else if (message.fromMe) Gravity.END else Gravity.START
        val corners = ThreadRows.corners(message.fromMe, item.joinedAbove, item.joinedBelow, look.radiusDp)
        bubble.background = if (notice) pill(context, bubbleFill) else shape(
            if (unsent) null else bubbleFill, radii(corners, density, rtl),
            if (unsent) p.outline else null, context.resources.getDimensionPixelSize(R.dimen.outline_width),
        )

        val texts = listOf(R.id.body, R.id.media_name)
        texts.forEach { row.findViewById<TextView>(it).setTextColor(on) }
        // A call has its mark beside the words, which say the same: the mark never carries the meaning alone.
        row.findViewById<TextView>(R.id.body).apply {
            gravity = if (notice) Gravity.CENTER_HORIZONTAL else Gravity.START
            val call = message.call.takeIf { !unsent }
            val icon = call?.let { context.getDrawable(if (it.video) R.drawable.ic_call_video else R.drawable.ic_call)?.mutate() }
            val size = textSize.toInt()
            icon?.setBounds(0, 0, size, size)
            icon?.setTintList(ColorStateList.valueOf(on))
            setCompoundDrawablesRelative(icon, null, null, null)
            compoundDrawablePadding = resources.getDimensionPixelSize(R.dimen.space_xs)
        }
        listOf(R.id.network_label, R.id.time, R.id.status, R.id.media_status).forEach { row.findViewById<TextView>(it).setTextColor(meta) }

        // The buttons of a media bubble are text on the bubble: the accent where it reads there, else the bubble's own text.
        fun buttons(view: View) {
            if (view is android.widget.Button) Look.of(context).paint(view, Look.Kind.TEXT, ground)
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount) buttons(view.getChildAt(i))
        }
        buttons(row.findViewById(R.id.bubble))

        row.findViewById<TextView>(R.id.sender).setTextColor(ThreadRows.senderColour(message.senderName, p, ground, look.ground.takeIf { !unsent }, look.networkColours))

        row.findViewById<TextView>(R.id.quote).apply {
            setTextColor(on)
            val bar = if (PaletteGenerator.contrast(p.accent, ground) >= PaletteGenerator.CONTROL) p.accent else on
            val layers = LayerDrawable(arrayOf(GradientDrawable().apply { setColor(bar) }))
            val width = resources.getDimensionPixelSize(R.dimen.quote_bar)
            layers.setLayerGravity(0, Gravity.START or Gravity.FILL_VERTICAL)
            layers.setLayerWidth(0, width)
            background = layers
            setPaddingRelative(width + resources.getDimensionPixelSize(R.dimen.space_s), paddingTop, paddingEnd, paddingBottom)
        }

        row.findViewById<TextView>(R.id.reactions).apply {
            val mine = message.reactions.any { it.mine }
            setTextColor(p.onSurface)
            setTypeface(null, if (mine) Typeface.BOLD else Typeface.NORMAL)
            val stroke = resources.getDimensionPixelSize(R.dimen.outline_width) * if (mine) 2 else 1
            background = pill(context, p.surface, if (mine) p.accent else p.outline, stroke)
            val h = resources.getDimensionPixelSize(R.dimen.space_m)
            val v = resources.getDimensionPixelSize(R.dimen.space_xs)
            setPadding(h, v, h, v)
            (layoutParams as LinearLayout.LayoutParams).topMargin = resources.getDimensionPixelSize(R.dimen.space_xs)
        }

        row.findViewById<TextView>(R.id.time).text = ThreadRows.clock(message.timestampMS, hour24 = Times.hour24(context))

        // The word stays; the icon only helps. Both take the meta colour, which reads on the bubble.
        row.findViewById<TextView>(R.id.status).apply {
            val icon = icon(context, ThreadRows.delivery(message.status).icon)
            val size = resources.getDimensionPixelSize(R.dimen.space_l).coerceAtLeast(textSize.toInt())
            icon?.setBounds(0, 0, size, size)
            icon?.setTintList(ColorStateList.valueOf(meta))
            setCompoundDrawablesRelative(icon, null, null, null)
            compoundDrawablePadding = resources.getDimensionPixelSize(R.dimen.space_xs)
        }

        row.findViewById<TextView>(R.id.network_label).apply {
            val chat = message.chat
            val mark = chat?.let { ChatRows.mark(it.network, labels, p, look.networkColours) }
            val drawable = mark?.let { MarksDrawable(context, listOf(it), ListLook(p, look.networkColours, look.density)) }
            drawable?.setBounds(0, 0, drawable.intrinsicWidth, drawable.intrinsicHeight)
            setCompoundDrawablesRelative(drawable, null, null, null)
            compoundDrawablePadding = resources.getDimensionPixelSize(R.dimen.space_xs)
        }
    }
}

/**
 * The two movements of the thread, both there to explain a change: a message that arrives while the screen is open
 * slides up a little and fades in, and the reply chip fades in when it moves to another network. Nothing moves on
 * keyboard actions, on opening the thread, on scrolling or on paging back; with animations switched off in the
 * system nothing moves at all.
 */
internal object ThreadMotion {
    const val ARRIVE_MS = 180L
    const val CHIP_MS = 150L
    private const val RISE_DP = 8f
    private const val CHIP_FROM = 0.35f

    /** One curve for both movements: quick start, long settle (ease-out quint-like). */
    val CURVE: android.view.animation.Interpolator = android.view.animation.PathInterpolator(0.23f, 1f, 0.32f, 1f)
    const val CUE_MS = 100L
    private const val CUE_FROM = 0.6f

    /** A row at rest: a recycled row may still be mid-way in an animation of its last message. */
    fun rest(view: View) {
        view.animate().cancel()
        view.setTag(R.id.arriving, null)
        view.alpha = 1f
        view.translationY = 0f
    }

    /** Whether [view] is still moving in with the message [id]: a refresh that rebinds the same row must not cut it short. */
    fun arriving(view: View, id: Any): Boolean = view.getTag(R.id.arriving) == id

    /**
     * A new row comes in: it fades in, and rises a little when it is someone else's message ([rise]); the owner's own
     * message is where they just typed it. With animations off a short fade (100 ms) is the only cue.
     */
    fun arrive(view: View, reduced: Boolean, rise: Boolean = true, id: Any? = null) {
        rest(view)
        if (reduced) {
            view.alpha = CUE_FROM
            if (id != null) view.setTag(R.id.arriving, id)
            view.animate().alpha(1f).setDuration(CUE_MS).setInterpolator(CURVE).withEndAction { view.setTag(R.id.arriving, null) }.start()
            return
        }
        view.alpha = 0f
        if (rise) view.translationY = RISE_DP * view.resources.displayMetrics.density
        if (id != null) view.setTag(R.id.arriving, id)
        view.animate().alpha(1f).translationY(0f).setDuration(ARRIVE_MS).setInterpolator(CURVE)
            .withEndAction { view.setTag(R.id.arriving, null) }.start()
    }

    fun chipChanged(view: View, reduced: Boolean) {
        rest(view)
        if (reduced) return
        view.alpha = CHIP_FROM
        view.animate().alpha(1f).setDuration(CHIP_MS).setInterpolator(CURVE).start()
    }
}

/** The rows of a thread: the bubble, its sender, quote, reactions and status, and the media of the message. */
internal class MessageAdapter(
    context: Context,
    private val media: MediaRows,
    private val open: (String) -> Unit,
    private val goTo: (Pair<ChatKey?, String>) -> Unit = {},
    private val menu: (Message) -> Unit = {},
    /** Turns down the call of a message; the screen says what came of it. */
    private val decline: (Message) -> Unit = {},
    /** Asks the owner about the new identity that a line of the thread speaks of. */
    private val identity: (Message) -> Unit = {},
) :
    ArrayAdapter<Message>(context, R.layout.message) {
    /** What each position says about its neighbours, in the order of the messages. */
    var rows = emptyList<MessageRow>()

    /** Whether the chat is on a network whose shared posts are links to its own site. */
    var shares = false

    /** Whether the thread is a group's: only there does a message carry its sender's name. */
    var group = false

    /** What each network is called; the thread of a person says which network each message came on. */
    var labels = emptyMap<String, String>()

    /** The look the rows are painted on; the screen sets it before it shows anything. */
    var look: ThreadLook = ThreadLook.of(context)

    /** Messages that arrived while the screen was open: each one moves in once, when its row is first drawn. */
    var fresh = emptySet<Pair<ChatKey?, String>>()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = (convertView ?: View.inflate(context, R.layout.message, null)) as LinearLayout
        val message = getItem(position)!!
        val item = rows.getOrNull(position)?.takeIf { it.message === message } ?: MessageRow(message, false, false, null, !message.fromMe && message.notice == "")
        view.findViewById<TextView>(R.id.network_label).apply {
            text = message.chat?.let { labels[it.network] ?: networkLabel(it.network) }.orEmpty()
            visibility = if (message.chat != null) View.VISIBLE else View.GONE
        }
        view.setOnLongClickListener { menu(message); true }
        Ui.longPressAction(view, if (message.notice == "") "React, reply, copy and more" else context.getString(R.string.thread_copy)) { menu(message) }
        view.findViewById<TextView>(R.id.quote).apply {
            val quote = message.replyTo.takeIf { !message.unsent }
            visibility = if (quote != null) View.VISIBLE else View.GONE
            text = quote?.let(MessageActions::quoteText).orEmpty()
            setOnClickListener { quote?.takeIf { !it.unsent && !it.missing }?.let { goTo(message.chat to it.messageID) } }
        }
        view.findViewById<TextView>(R.id.reactions).apply {
            val shown = if (message.unsent) emptyList() else message.reactions
            visibility = if (shown.isEmpty()) View.GONE else View.VISIBLE
            text = MessageActions.summary(shown)
            contentDescription = shown.joinToString(", ") { r -> "${r.emoji} ${r.count}" + if (r.mine) " (yours)" else "" }
        }
        view.findViewById<TextView>(R.id.sender).apply {
            text = message.senderName
            visibility = if (item.showSender && group) View.VISIBLE else View.GONE
        }
        view.findViewById<TextView>(R.id.body).apply {
            text = if (message.unsent) "Message unsent" else message.call?.let { CallLines.label(it, message.fromMe) } ?: message.body
            setTypeface(null, if (message.unsent) android.graphics.Typeface.ITALIC else android.graphics.Typeface.NORMAL)
            // A file's name is already shown with the file.
            visibility = if (!message.unsent && message.media != null && (message.body.isEmpty() || message.body == message.media.name)) View.GONE else View.VISIBLE
            // Only such a line takes a tap of its own; on every other one it goes to the row.
            if (message.notice == "key-changed") setOnClickListener { identity(message) } else {
                setOnClickListener(null)
                isClickable = false
            }
        }
        view.findViewById<Button>(R.id.call_decline).apply {
            visibility = if (message.actions.decline && !message.unsent) View.VISIBLE else View.GONE
            setOnClickListener { decline(message) }
        }
        view.findViewById<Button>(R.id.open_in_instagram).apply {
            val link = if (shares || message.chat?.let { Accounts.kindOf(it.network) } == NetworkKind.INSTAGRAM) instagramLink(message.body) else null
            visibility = if (link != null) View.VISIBLE else View.GONE
            setOnClickListener { link?.let(open) }
        }
        view.findViewById<TextView>(R.id.status).apply {
            val shield = if (message.unverified) context.getString(R.string.matrix_unverified_sender) else ""
            text = listOf(ThreadRows.statusLine(message), shield).filter { it.isNotEmpty() }.joinToString(" · ")
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }
        view.findViewById<View>(R.id.meta).visibility = if (message.notice == "") View.VISIBLE else View.GONE
        media.bind(view, message)
        Bubbles.style(view, item, look, labels)
        if (message.inThread in fresh) {
            fresh = fresh - message.inThread
            ThreadMotion.arrive(view, Motion.reduced(context), rise = !message.fromMe, id = message.inThread)
        } else if (!ThreadMotion.arriving(view, message.inThread)) {
            ThreadMotion.rest(view)
        }
        return view
    }
}
