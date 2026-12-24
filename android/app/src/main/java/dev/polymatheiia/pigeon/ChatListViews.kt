package dev.polymatheiia.pigeon

import android.content.Context
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.TextView

/** The owner's look as the chat list draws it: the palette (accent and network colours), and the row density. */
internal class ListLook(val palette: Palette, val networkColours: Boolean, val density: Density) {
    companion object {
        fun of(context: Context): ListLook {
            val settings = AppSettings(context)
            return ListLook(Look.of(context).palette, settings.networkColours, settings.density)
        }
    }
}

/**
 * A scroll view that takes at most 35% (MAX_SHARE) of the screen's height: what is above the chat list scrolls inside it
 * instead of pushing the list off the screen.
 */
internal class HeaderScrollView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : android.widget.ScrollView(context, attrs) {
    init {
        // What is cut at the lower edge fades out, which says that there is more.
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(resources.getDimensionPixelSize(R.dimen.space_xl))
    }

    /** How much of the screen it may take. */
    var maxShare = MAX_SHARE
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        // The title bar above counts toward the share: it is measured first, being earlier in the same column.
        val bar = (parent as? ViewGroup)?.findViewById<View>(R.id.top_bar)?.measuredHeight ?: 0
        val screen = resources.displayMetrics.heightPixels
        val cap = maxOf((screen * maxShare).toInt() - bar, (screen * MIN_SHARE).toInt())
        super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(cap, MeasureSpec.AT_MOST))
    }

    companion object {
        const val MAX_SHARE = 0.35f
        const val MIN_SHARE = 0.2f
    }
}

/** Wraps its children onto more lines instead of clipping them: a row with five badges at a large font. */
internal class FlowRow @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ViewGroup(context, attrs) {
    private val gap = resources.getDimensionPixelSize(R.dimen.space_xs)

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val limit = MeasureSpec.getSize(widthSpec) - paddingStart - paddingEnd
        var x = 0
        var y = 0
        var line = 0
        var widest = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            child.measure(MeasureSpec.makeMeasureSpec(limit, MeasureSpec.AT_MOST), MeasureSpec.UNSPECIFIED)
            if (x > 0 && x + child.measuredWidth > limit) {
                y += line + gap
                x = 0
                line = 0
            }
            x += child.measuredWidth + gap
            line = maxOf(line, child.measuredHeight)
            widest = maxOf(widest, x - gap)
        }
        setMeasuredDimension(
            resolveSize(widest + paddingStart + paddingEnd, widthSpec),
            resolveSize(y + line + paddingTop + paddingBottom, heightSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val limit = r - l - paddingStart - paddingEnd
        var x = 0
        var y = 0
        var line = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            if (x > 0 && x + child.measuredWidth > limit) {
                y += line + gap
                x = 0
                line = 0
            }
            val left = if (layoutDirection == LAYOUT_DIRECTION_RTL) r - l - paddingStart - x - child.measuredWidth else paddingStart + x
            child.layout(left, paddingTop + y, left + child.measuredWidth, paddingTop + y + child.measuredHeight)
            x += child.measuredWidth + gap
            line = maxOf(line, child.measuredHeight)
        }
    }
}

/**
 * The marks of a row's networks, drawn beside the network's name: a ring with the network's letter in it, one
 * per network. The ring and the letter take the network's colour only when [colours] has one; otherwise they are
 * the plain text and outline colours, so the letter, not the colour, tells the networks apart.
 */
internal class MarksDrawable(private val context: Context, private val marks: List<NetworkMark>, private val look: ListLook) : Drawable() {
    val colours: List<Int?> = marks.map { it.colour }

    // Small beside the 12 sp network name: a 10 sp letter in a ring about 17 dp across.
    private val letterSize = android.util.TypedValue.applyDimension(android.util.TypedValue.COMPLEX_UNIT_SP, 10f, context.resources.displayMetrics)
    private val diameter = Math.round(letterSize * 1.7f)
    private val gap = context.resources.getDimensionPixelSize(R.dimen.space_xs)
    private val stroke = context.resources.displayMetrics.density * 1.5f
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = look.palette.surfaceContainerHigh }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = stroke }
    private val letter = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = letterSize
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    override fun getIntrinsicWidth() = marks.size * diameter + maxOf(0, marks.size - 1) * gap
    override fun getIntrinsicHeight() = diameter

    override fun draw(canvas: Canvas) {
        val radius = diameter / 2f
        val baseline = bounds.top + radius - (letter.ascent() + letter.descent()) / 2f
        marks.forEachIndexed { i, mark ->
            val cx = bounds.left + i * (diameter + gap) + radius
            val cy = bounds.top + radius
            canvas.drawCircle(cx, cy, radius, fill)
            ring.color = mark.colour ?: look.palette.outline
            canvas.drawCircle(cx, cy, radius - stroke / 2f, ring)
            letter.color = mark.colour ?: look.palette.onSurface
            canvas.drawText(mark.letter, cx, baseline, letter)
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(filter: ColorFilter?) {}

    @Deprecated("Required by Drawable")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** The first letter or digit of a name as a capital, or "?" when it has none. */
internal fun initialOf(name: String): String =
    name.codePoints().filter(Character::isLetterOrDigit).findFirst().let {
        if (it.isPresent) String(Character.toChars(Character.toUpperCase(it.asInt))) else "?"
    }

/** The first letter of a name in a filled square, where a row has no picture; the row clips it to a circle as it does a picture. */
internal class InitialDrawable(val letter: String, private val palette: Palette) : Drawable() {
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.onAccentContainer
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    override fun draw(canvas: Canvas) {
        text.textSize = bounds.height() * 0.42f
        canvas.save()
        canvas.clipRect(bounds)
        canvas.drawColor(palette.accentContainer)
        canvas.drawText(letter, bounds.exactCenterX(), bounds.exactCenterY() - (text.ascent() + text.descent()) / 2f, text)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(filter: ColorFilter?) {}

    @Deprecated("Required by Drawable")
    override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** The rows of the chat list, and the headings between them; a heading is no row and takes no touch. */
internal class PersonRowAdapter(private val context: Context) : BaseAdapter() {
    var labels = emptyMap<String, String>()
    var look: ListLook = ListLook.of(context)

    /** What a long press on a row does; it is also an action a screen reader can pick by name. */
    var more: (PersonRow) -> Unit = {}
    private var items = emptyList<ListItem>()

    fun show(list: List<ListItem>) {
        items = list
        notifyDataSetChanged()
    }

    override fun getCount() = items.size
    override fun getItem(position: Int): ListItem = items[position]
    override fun getItemId(position: Int) = position.toLong()
    override fun getViewTypeCount() = 2
    override fun getItemViewType(position: Int) = if (items[position] is ListItem.Header) 0 else 1
    override fun isEnabled(position: Int) = items[position] is ListItem.Row

    private fun px(dimen: Int) = context.resources.getDimensionPixelSize(dimen)

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = when (val item = items[position]) {
        is ListItem.Header -> header(item, convertView)
        is ListItem.Row -> row(item.row, convertView)
    }

    private fun header(item: ListItem.Header, convertView: View?): View =
        ((convertView as? TextView) ?: TextView(context).apply {
            setTextAppearance(R.style.TextAppearance_App_Caption)
            typeface = Typeface.DEFAULT_BOLD
            isAccessibilityHeading = true
            isFocusable = false
            setPadding(px(R.dimen.space_l), px(R.dimen.space_m), px(R.dimen.space_l), px(R.dimen.space_xs))
        }).apply {
            text = item.title
            setTextColor(look.palette.accent)
        }

    private fun row(row: PersonRow, convertView: View?): View {
        val view = convertView ?: View.inflate(context, R.layout.chat_row, null)
        RowPainter(context, look).paint(
            view, row.name.ifEmpty { UNNAMED }, row.unread, row.preview,
            ChatRows.time(row.lastActivityMS, System.currentTimeMillis(), hour24 = Times.hour24(context)),
            ChatRows.networkText(row, labels, hour24 = Times.hour24(context)), ChatRows.marks(row, labels, look.palette, look.networkColours), ChatRows.badges(row),
        )
        Pictures.show(context, view.findViewById(R.id.picture), row.picture, InitialDrawable(initialOf(row.name), look.palette))
        Ui.longPressAction(view, "Pin, snooze, folders and more") { more(row) }
        return view
    }
}

/** Clips a picture to a circle. */
internal fun View.clipToCircle() {
    outlineProvider = ROUND
    clipToOutline = true
}

private val ROUND = object : android.view.ViewOutlineProvider() {
    override fun getOutline(view: View, outline: android.graphics.Outline) {
        outline.setOval(0, 0, view.width, view.height)
    }
}

/** Draws the chat row layout on the owner's look: the one place a person row and a search result row get their colours, sizes and marks. */
internal class RowPainter(private val context: Context, private val look: ListLook) {
    private fun px(dimen: Int) = context.resources.getDimensionPixelSize(dimen)

    fun paint(view: View, name: String, bold: Boolean, preview: String, time: String, networkText: String, marks: List<NetworkMark>, badges: List<Badge>) {
        val weight = Typeface.defaultFromStyle(if (bold) Typeface.BOLD else Typeface.NORMAL)
        val palette = look.palette
        val density = look.density
        val metrics = context.resources.displayMetrics
        view.minimumHeight = Math.round(ChatRows.scaled(64, density) * metrics.density)
        val pad = Math.round(10 * metrics.density) * density.percent / 100
        view.setPadding(px(R.dimen.space_l), pad, px(R.dimen.space_l), pad)
        view.background = RippleDrawable(ColorStateList.valueOf(palette.accentContainer), null, android.graphics.drawable.ColorDrawable(0xFF000000.toInt()))
        view.findViewById<View>(R.id.picture).clipToCircle()

        view.findViewById<TextView>(R.id.name).apply {
            text = name
            typeface = weight
            setTextColor(palette.onSurface)
        }
        view.findViewById<TextView>(R.id.preview).apply {
            text = preview
            typeface = weight
            setTextColor(palette.muted)
        }
        view.findViewById<TextView>(R.id.time).apply {
            text = time
            setTextColor(palette.muted)
            fontFeatureSettings = "tnum"
            visibility = View.VISIBLE
        }
        view.findViewById<TextView>(R.id.network).apply {
            // Only the mark is drawn; the network's name (and snooze/pin words) is said by screen readers.
            text = ""
            contentDescription = networkText
            setTextColor(palette.muted)
            val drawable = MarksDrawable(context, marks, look)
            drawable.setBounds(0, 0, drawable.intrinsicWidth, drawable.intrinsicHeight)
            setCompoundDrawablesRelative(drawable, null, null, null)
            compoundDrawablePadding = 0
        }
        view.findViewById<FlowRow>(R.id.badges).apply {
            removeAllViews()
            for (badge in badges) addView(pill(badge))
            visibility = if (badges.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    /** Words in a small rounded box. Unread is filled with the accent; the rest are outlined, so the fill is not the only sign. */
    private fun pill(badge: Badge) = TextView(context).apply {
        text = badge.text
        setTextAppearance(R.style.TextAppearance_App_Caption)
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12f)
        val unread = badge.kind == BadgeKind.UNREAD
        setTextColor(if (unread) look.palette.onAccent else look.palette.muted)
        typeface = if (unread) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        setPadding(px(R.dimen.space_s), 0, px(R.dimen.space_s), 0)
        background = GradientDrawable().apply {
            cornerRadius = px(R.dimen.radius_l).toFloat()
            setColor(if (unread) look.palette.accent else look.palette.surfaceContainerHigh)
        }
        // Pinned and snoozed are already said by the network mark's description; the others are said only here.
        importantForAccessibility = if (badge.kind == BadgeKind.PINNED || badge.kind == BadgeKind.SNOOZED) View.IMPORTANT_FOR_ACCESSIBILITY_NO else View.IMPORTANT_FOR_ACCESSIBILITY_YES
    }
}
