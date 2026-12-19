package dev.quemachine.unifiedmessenger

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
import android.widget.LinearLayout
import android.widget.TextView

/** A bubble: as wide as its content, never wider than this share of the row, so the other side stays free. */
class BubbleLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : LinearLayout(context, attrs) {
    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val limit = (MeasureSpec.getSize(widthSpec) * MAX_SHARE).toInt()
        val capped = if (MeasureSpec.getMode(widthSpec) == MeasureSpec.UNSPECIFIED) widthSpec else MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST)
        super.onMeasure(capped, heightSpec)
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
            val dark = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            val palette = LookChoices.resolved(settings, dark)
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
        val bubbleFill = if (message.fromMe) p.bubbleOut else p.bubbleIn
        // An unsent message is an outline with no fill: the bubble is gone, only the line that says so stays.
        val ground = if (unsent) look.ground else bubbleFill
        val on = if (unsent) p.onSurface else if (message.fromMe) p.onBubbleOut else p.onBubbleIn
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
        (bubble.layoutParams as LinearLayout.LayoutParams).gravity = if (message.fromMe) Gravity.END else Gravity.START
        val corners = ThreadRows.corners(message.fromMe, item.joinedAbove, item.joinedBelow, look.radiusDp)
        bubble.background = shape(
            if (unsent) null else bubbleFill, radii(corners, density, rtl),
            if (unsent) p.outline else null, context.resources.getDimensionPixelSize(R.dimen.outline_width),
        )

        val texts = listOf(R.id.body, R.id.media_name)
        texts.forEach { row.findViewById<TextView>(it).setTextColor(on) }
        listOf(R.id.network_label, R.id.time, R.id.status, R.id.media_status).forEach { row.findViewById<TextView>(it).setTextColor(meta) }

        // The buttons of a media bubble are text on the bubble: the accent where it reads there, else the bubble's own text.
        fun buttons(view: View) {
            if (view is android.widget.Button) Ui.text(view, p, ground)
            if (view is android.view.ViewGroup) for (i in 0 until view.childCount) buttons(view.getChildAt(i))
        }
        buttons(row.findViewById(R.id.bubble))

        row.findViewById<TextView>(R.id.sender).setTextColor(ThreadRows.senderColour(message.senderName, p, ground, look.ground.takeIf { !unsent }))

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

        row.findViewById<TextView>(R.id.time).text = ThreadRows.clock(message.timestampMS)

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
            val mark = chat?.let {
                val label = labels[it.network] ?: networkLabel(it.network)
                val letter = LookChoices.MARKS[it.network] ?: if (it.network.startsWith("whatsapp")) "W" else label.take(1).uppercase()
                NetworkMark(it.network, label, letter, if (look.networkColours) ChatRows.colourOf(it.network, p) else null)
            }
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

    /** A row at rest: a recycled row may still be mid-way in an animation of its last message. */
    fun rest(view: View) {
        view.animate().cancel()
        view.alpha = 1f
        view.translationY = 0f
    }

    fun arrive(view: View, reduced: Boolean) {
        rest(view)
        if (reduced) return
        view.alpha = 0f
        view.translationY = RISE_DP * view.resources.displayMetrics.density
        view.animate().alpha(1f).translationY(0f).setDuration(ARRIVE_MS).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }

    fun chipChanged(view: View, reduced: Boolean) {
        rest(view)
        if (reduced) return
        view.alpha = CHIP_FROM
        view.animate().alpha(1f).setDuration(CHIP_MS).setInterpolator(android.view.animation.DecelerateInterpolator()).start()
    }
}
