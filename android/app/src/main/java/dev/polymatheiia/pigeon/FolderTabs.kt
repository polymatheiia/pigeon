package dev.polymatheiia.pigeon

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.LayerDrawable
import android.provider.Settings
import android.text.style.ReplacementSpan
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat

/**
 * A tab: "All" (folder 0, never a real folder) or a folder. [count] is the unread chats that are not muted, and the
 * end of [text] when there are any. [spoken] is the name a screen reader says, with the muted ones too.
 */
class FolderTab(val folderID: Long, val name: String, val icon: String, val text: String, val spoken: String, val count: Int) {
    val isAll get() = folderID == 0L
}

/** The fixed set of folder icons, by the name the engine keeps. A name that is not here means no icon. */
object FolderIcons {
    private val all = linkedMapOf(
        "star" to R.drawable.ic_folder_star,
        "heart" to R.drawable.ic_folder_heart,
        "home" to R.drawable.ic_folder_home,
        "people" to R.drawable.ic_folder_people,
        "briefcase" to R.drawable.ic_folder_briefcase,
        "book" to R.drawable.ic_folder_book,
        "bell" to R.drawable.ic_folder_bell,
        "chat" to R.drawable.ic_folder_chat,
    )
    val names: List<String> = all.keys.toList()

    /** The picture of an icon name, or 0. */
    fun drawable(name: String): Int = all[name] ?: 0
}

object FolderTabs {
    fun model(folders: List<Folder>, allUnread: Int, allMuted: Int): List<FolderTab> =
        listOf(tab(0, "All", "", allUnread, allMuted)) + folders.map { tab(it.id, it.name, it.icon, it.unread, it.mutedUnread) }

    private fun tab(id: Long, name: String, icon: String, unread: Int, muted: Int): FolderTab {
        val spoken = buildList {
            add(name)
            if (unread > 0) add("$unread unread")
            if (muted > 0) add(if (unread > 0) "$muted more unread in muted chats" else "$muted unread in muted chats")
        }.joinToString(", ")
        return FolderTab(id, name, icon, if (unread > 0) "$name $unread" else name, spoken, unread)
    }
}

/** A number in a small filled pill, in the colours of the "Unread" badge of a row. */
class CountPill(private val fill: Int, private val ink: Int, private val side: Int) : ReplacementSpan() {
    private fun small(paint: Paint) = Paint(paint).apply {
        textSize = paint.textSize * 0.8f
        typeface = Typeface.DEFAULT_BOLD
    }

    /** Never narrower than high, so that one digit sits in a circle. */
    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        fm?.let { paint.getFontMetricsInt(it) }
        val height = paint.fontMetrics.run { descent - ascent }
        return Math.ceil(maxOf(small(paint).measureText(text, start, end) + side, height).toDouble()).toInt()
    }

    override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
        val line = paint.fontMetrics
        val width = getSize(paint, text, start, end, null)
        val box = RectF(x, y + line.ascent, x + width, y + line.descent)
        val number = small(paint)
        number.color = fill
        canvas.drawRoundRect(box, box.height() / 2, box.height() / 2, number)
        number.color = ink
        val middle = box.centerY() - (number.fontMetrics.ascent + number.fontMetrics.descent) / 2
        canvas.drawText(text, start, end, x + (width - number.measureText(text, start, end)) / 2, middle, number)
    }
}

/** True when the owner turned system animations off: nothing here should then move to get its point across. */
object Motion {
    /** Brings a row into view: a jump when animations are off, a smooth scroll otherwise. */
    fun scrollTo(list: android.widget.ListView, index: Int) {
        if (reduced(list.context)) list.setSelection(index) else list.smoothScrollToPosition(index)
    }

    fun reduced(context: Context): Boolean = runCatching {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }.getOrDefault(false)
}

/**
 * The folder tabs above the list. A row that scrolls sideways (never wraps), each tab at least 48 dp, announced by
 * a screen reader as a tab list: "Work, 3 unread, Tab, selected, 2 of 4". The chosen tab is told by a bar under it
 * and bold type as well as by colour.
 */
class FolderTabBar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : HorizontalScrollView(context, attrs) {
    private val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
    private var count = 0
    private var shown: Long? = null
    private var touching = false

    /** Whether a finger is down on the bar: it is then not moved under it. */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> touching = true
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> touching = false
        }
        return super.dispatchTouchEvent(ev)
    }

    init {
        isHorizontalScrollBarEnabled = false
        // The tab that is cut by the edge says there are more.
        isHorizontalFadingEdgeEnabled = true
        setFadingEdgeLength(resources.getDimensionPixelSize(R.dimen.space_xl))
        addView(row, ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        contentDescription = context.getString(R.string.folders_open)
        ViewCompat.setAccessibilityDelegate(this, object : androidx.core.view.AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.setCollectionInfo(
                    AccessibilityNodeInfoCompat.CollectionInfoCompat.obtain(1, count, false, AccessibilityNodeInfoCompat.CollectionInfoCompat.SELECTION_MODE_SINGLE),
                )
            }
        })
    }

    private fun px(dimen: Int) = resources.getDimensionPixelSize(dimen)

    fun show(tabs: List<FolderTab>, selected: Long, palette: Palette, pick: (Long) -> Unit) {
        count = tabs.size
        row.removeAllViews()
        var selectedView: View? = null
        tabs.forEachIndexed { index, tab ->
            val chosen = tab.folderID == selected
            val view = TextView(context).apply {
                text = if (tab.count == 0) tab.text else android.text.SpannableString(tab.text).apply {
                    setSpan(CountPill(palette.accent, palette.onAccent, px(R.dimen.space_s)), length - tab.count.toString().length, length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                contentDescription = tab.spoken
                setTextAppearance(R.style.TextAppearance_App_Body)
                maxLines = 1
                maxWidth = px(R.dimen.content_max_width)
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                minHeight = px(R.dimen.touch_min)
                minWidth = px(R.dimen.touch_min)
                setPadding(px(R.dimen.space_l), 0, px(R.dimen.space_l), 0)
                isClickable = true
                isFocusable = true
                isSelected = chosen
                typeface = if (chosen) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (chosen) palette.accent else palette.onSurface)
                val picture = FolderIcons.drawable(tab.icon)
                if (picture != 0) {
                    val icon = context.getDrawable(picture)!!.mutate()
                    val size = Math.round(textSize * 1.2f)
                    icon.setBounds(0, 0, size, size)
                    icon.setTintList(ColorStateList.valueOf(if (chosen) palette.accent else palette.onSurface))
                    setCompoundDrawablesRelative(icon, null, null, null)
                    compoundDrawablePadding = px(R.dimen.space_xs)
                }
                // A bar under the chosen tab; the others have none, so colour is not the only difference.
                background = Ui.ripple(LayerDrawable(arrayOf(ColorDrawable(Color.TRANSPARENT), ColorDrawable(if (chosen) palette.accent else Color.TRANSPARENT))).apply {
                    setLayerGravity(1, Gravity.BOTTOM)
                    setLayerHeight(1, Math.round(3 * resources.displayMetrics.density))
                }, palette)
                setOnClickListener { pick(tab.folderID) }
                ViewCompat.setAccessibilityDelegate(this, object : androidx.core.view.AccessibilityDelegateCompat() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                        super.onInitializeAccessibilityNodeInfo(host, info)
                        info.roleDescription = context.getString(R.string.folders_tab)
                        info.isSelected = host.isSelected
                        info.setCollectionItemInfo(
                            AccessibilityNodeInfoCompat.CollectionItemInfoCompat.obtain(0, 1, index, 1, false, host.isSelected),
                        )
                    }
                })
            }
            row.addView(view)
            if (chosen) selectedView = view
        }
        // The bar follows the selection when it changes, not on every rebuild, and never while a finger is on it.
        val changed = shown != selected
        shown = selected
        selectedView?.takeIf { changed && !touching }?.let { chosen ->
            post {
                if (touching) return@post
                val x = chosen.left - (width - chosen.width) / 2
                if (Motion.reduced(context)) scrollTo(maxOf(0, x), 0) else smoothScrollTo(maxOf(0, x), 0)
            }
        }
    }
}
