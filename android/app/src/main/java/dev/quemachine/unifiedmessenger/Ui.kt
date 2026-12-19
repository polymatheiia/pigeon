package dev.quemachine.unifiedmessenger

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.Button
import android.widget.EditText
import android.widget.TextView

/**
 * What the Kotlin-built screens use instead of pixels and fixed colours: sizes in dp and sp, the owner's resolved
 * palette, and buttons and dialogs painted on it. Layouts in XML get the same from the tokens; this is the code's way in.
 */
internal object Ui {
    /** What a button is: filled with the accent, text only, outlined, or left alone because its screen paints it. */
    enum class Kind { FILLED, TEXT, KEEP }

    fun dark(context: Context) =
        context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    /** The owner's palette as drawn in this context's theme. */
    fun palette(context: Context): Palette = LookChoices.resolved(AppSettings(context), dark(context))

    fun dp(context: Context, value: Float): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics).toInt()
    fun dp(context: Context, value: Int): Int = dp(context, value.toFloat())

    /** The size of [value] sp in px at the font size now in force (not linear on Android 14). */
    fun sp(context: Context, value: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, context.resources.displayMetrics)

    fun space(context: Context, id: Int) = context.resources.getDimensionPixelSize(id)

    fun kindOf(button: Button): Kind {
        (button.getTag(R.id.look_kind) as? Kind)?.let { return it }
        return when (button.tag) {
            "text" -> Kind.TEXT
            "keep" -> Kind.KEEP
            else -> Kind.FILLED
        }
    }

    /**
     * A long press opens something: a screen reader is told so by name, as an action of its own beside the others, since a
     * long press is not something it can be asked for in words. The same call again on a reused row replaces the action.
     */
    fun longPressAction(view: View, label: String, run: () -> Unit) {
        androidx.core.view.ViewCompat.replaceAccessibilityAction(
            view,
            androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat(R.id.long_press_action, label),
            label,
        ) { _, _ -> run(); true }
    }

    fun keep(button: Button) = button.setTag(R.id.look_kind, Kind.KEEP)

    private fun shape(context: Context, fill: Int, stroke: Int? = null) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = context.resources.getDimension(R.dimen.radius_m)
        setColor(fill)
        if (stroke != null) setStroke(Math.max(1, context.resources.getDimensionPixelSize(R.dimen.outline_width)), stroke)
    }

    /**
     * A filled button on the accent. A disabled one is flat and outlined and its text is the muted colour, so the
     * state is not told by colour alone: it is also not pressable and the screen reader says "disabled".
     */
    fun filled(button: Button, p: Palette) {
        val context = button.context
        button.setTag(R.id.look_kind, Kind.FILLED)
        val enabled = shape(context, p.accent)
        val disabled = shape(context, p.surfaceContainerHigh, p.outline)
        val states = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), disabled)
            addState(intArrayOf(), enabled)
        }
        button.background = RippleDrawable(ColorStateList.valueOf(withAlpha(p.onAccent, 0x40)), states, null)
        button.setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(p.muted, p.onAccent),
        ))
        floor(button)
    }

    /** Text only, in the accent where that reads on [ground], else in the body text colour. */
    fun text(button: Button, p: Palette, ground: Int = p.surface) {
        button.setTag(R.id.look_kind, Kind.TEXT)
        button.background = RippleDrawable(ColorStateList.valueOf(withAlpha(p.accent, 0x30)), null, ColorDrawable(0xFF000000.toInt()))
        button.setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(p.muted, textOn(p, ground)),
        ))
        floor(button)
    }

    /** The accent as text on [ground] if it has 4.5 to 1 there, else the plain text colour. */
    fun textOn(p: Palette, ground: Int): Int =
        if (PaletteGenerator.contrast(p.accent, ground) >= PaletteGenerator.TEXT) p.accent
        else if (PaletteGenerator.contrast(p.onSurface, ground) >= PaletteGenerator.TEXT) p.onSurface
        else if (PaletteGenerator.contrast(0xFF000000.toInt(), ground) >= PaletteGenerator.contrast(0xFFFFFFFF.toInt(), ground)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()

    /** A button that is one of a few choices: the chosen one filled and bold, the others outlined, and the state said in words too. */
    fun choice(button: Button, chosen: Boolean, p: Palette) {
        keep(button)
        if (chosen) {
            filled(button, p)
        } else {
            val outline = shape(button.context, p.surface, p.outline)
            button.background = RippleDrawable(ColorStateList.valueOf(withAlpha(p.accent, 0x30)), outline, null)
            button.setTextColor(p.onSurface)
        }
        keep(button)
        button.typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, if (chosen) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        if (android.os.Build.VERSION.SDK_INT >= 30) button.stateDescription = if (chosen) "Selected" else "Not selected"
    }

    /** A button is at least 48 dp each way and its text at least 12 sp. */
    private fun floor(button: Button) {
        val touch = button.resources.getDimensionPixelSize(R.dimen.touch_min)
        button.minHeight = Math.max(button.minHeight, touch)
        button.minimumHeight = Math.max(button.minimumHeight, touch)
        val floor = sp(button.context, 12f)
        if (button.textSize < floor) button.setTextSize(TypedValue.COMPLEX_UNIT_PX, floor)
    }

    /** Puts every button under [root] on the palette, by what kind of button it is. */
    fun restyle(root: View, p: Palette) {
        if (root is Button) {
            when (kindOf(root)) {
                Kind.FILLED -> filled(root, p)
                Kind.TEXT -> text(root, p)
                Kind.KEEP -> {}
            }
        }
        if (root is ViewGroup) for (i in 0 until root.childCount) restyle(root.getChildAt(i), p)
    }

    /** A line of words in the type scale. */
    fun label(context: Context, text: CharSequence, appearance: Int = R.style.TextAppearance_App_Body) = TextView(context).apply {
        setTextAppearance(appearance)
        this.text = text
    }

    /** A code to be typed on another device: large, selectable, wrapping. */
    fun code(context: Context, id: Int, text: CharSequence) = label(context, text, R.style.TextAppearance_App_Code).apply {
        this.id = id
        setTextIsSelectable(true)
        // A long code on a large font goes onto a second line, where a single line would be cut.
        setHorizontallyScrolling(false)
    }

    /** The views one under the other with room between them, buttons across the width, all on the owner's palette. */
    fun form(context: Context, views: List<View>): View {
        val p = palette(context)
        val gap = space(context, R.dimen.space_m)
        val column = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val side = space(context, R.dimen.space_l)
            setPadding(side, side, side, side)
            for (view in views) {
                addView(view, android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = gap })
            }
            restyle(this, p)
        }
        // A form taller than the room it has (a large font, the keyboard up) scrolls: its last button can be reached.
        return android.widget.ScrollView(context).apply {
            isFillViewport = true
            addView(column, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
    }

    /** The screen a context belongs to, through the wrappers a dialog builder puts around it. */
    fun activityOf(context: Context): ThemedActivity? {
        var c: Context? = context
        while (c is android.content.ContextWrapper) {
            if (c is ThemedActivity) return c
            c = c.baseContext
        }
        return null
    }

    fun withAlpha(colour: Int, alpha: Int) = (colour and 0xFFFFFF) or (alpha shl 24)

    /** Paints an open dialog on the palette: its surface, its text, its buttons. */
    fun dialog(dialog: AlertDialog, p: Palette = palette(dialog.context)) {
        val window = dialog.window ?: return
        val context = dialog.context
        window.setBackgroundDrawable(GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.resources.getDimension(R.dimen.radius_l)
            setColor(p.surfaceContainerHigh)
        })
        paintDialogViews(window.decorView, p)
        // A list makes its rows as it scrolls, long after the first paint: each new row is painted when it is added.
        dialog.listView?.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: View, child: View) = paintDialogViews(child, p)
            override fun onChildViewRemoved(parent: View, child: View) {}
        })
    }

    private fun paintDialogViews(root: View, p: Palette) {
        val context = root.context
        fun paint(view: View) {
            when {
                view is Button -> {
                    text(view, p, p.surfaceContainerHigh)
                    view.minHeight = context.resources.getDimensionPixelSize(R.dimen.touch_min)
                }
                view is EditText -> {
                    view.setTextColor(p.onSurface)
                    view.setHintTextColor(p.muted)
                }
                view is TextView -> {
                    view.setTextColor(p.onSurface)
                    (view as? android.widget.CheckedTextView)?.checkMarkTintList = ColorStateList.valueOf(p.accent)
                    if (view.parent is AbsListView) view.minimumHeight = context.resources.getDimensionPixelSize(R.dimen.touch_min)
                }
            }
            if (view is ViewGroup) for (i in 0 until view.childCount) paint(view.getChildAt(i))
        }
        paint(root)
    }
}

/** Shows the dialog on the owner's palette. A list shown by the dialog is painted when its rows exist, so it is painted again after a layout. */
internal fun AlertDialog.Builder.showThemed(): AlertDialog {
    val dialog = create()
    dialog.setOnShowListener { shown ->
        val alert = shown as AlertDialog
        Ui.dialog(alert)
        // Rows of a list are made as it is first laid out.
        alert.window?.decorView?.viewTreeObserver?.addOnGlobalLayoutListener(object : android.view.ViewTreeObserver.OnGlobalLayoutListener {
            private var done = false
            override fun onGlobalLayout() {
                if (done) return
                done = true
                alert.window?.decorView?.viewTreeObserver?.removeOnGlobalLayoutListener(this)
                Ui.dialog(alert)
            }
        })
    }
    // A dialog left open when its screen goes would sit on a dead window.
    Ui.activityOf(context)?.track(dialog)
    dialog.show()
    return dialog
}
