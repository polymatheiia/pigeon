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
 * palette, and the painters a screen's Look uses for buttons. Layouts in XML get the same from the tokens; this is the code's way in.
 */
internal object Ui {
    fun dp(context: Context, value: Float): Int = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics).toInt()
    fun dp(context: Context, value: Int): Int = dp(context, value.toFloat())

    /** The size of [value] sp in px at the font size now in force (not linear on Android 14). */
    fun sp(context: Context, value: Float): Float = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, context.resources.displayMetrics)

    fun space(context: Context, id: Int) = context.resources.getDimensionPixelSize(id)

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

    /** The accent's container with the text that reads on it: the actions that sit beside the screen's one filled action. */
    fun tonal(button: Button, p: Palette) {
        val context = button.context
        val enabled = shape(context, p.accentContainer)
        val disabled = shape(context, p.surfaceContainerHigh, p.outline)
        val states = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(-android.R.attr.state_enabled), disabled)
            addState(intArrayOf(), enabled)
        }
        button.background = RippleDrawable(ColorStateList.valueOf(withAlpha(p.onAccentContainer, 0x40)), states, null)
        button.setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(p.muted, p.onAccentContainer),
        ))
        floor(button)
    }

    /** Text only, in the accent where that reads on [ground], else in the body text colour. */
    fun text(button: Button, p: Palette, ground: Int = p.surface) {
        button.background = RippleDrawable(ColorStateList.valueOf(withAlpha(p.accent, 0x30)), null, ColorDrawable(0xFF000000.toInt()))
        button.setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(p.muted, textOn(p, ground)),
        ))
        floor(button)
    }

    /**
     * A radio or a switch: no fill, the words in the text colour on the screen's ground, the mark tinted. A checked mark is
     * the accent where that reads (else the text colour) and an unchecked one the muted colour, and the state is also
     * the mark's shape and place (the dot, the thumb's side), so it is not told by colour alone.
     */
    fun control(button: Button, p: Palette) {
        button.background = RippleDrawable(ColorStateList.valueOf(withAlpha(p.accent, 0x30)), null, ColorDrawable(0xFF000000.toInt()))
        button.setTextColor(ColorStateList(
            arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
            intArrayOf(p.muted, p.onSurface),
        ))
        val on = textOn(p, p.surface)
        val checked = intArrayOf(android.R.attr.state_checked)
        val marks = ColorStateList(arrayOf(checked, intArrayOf()), intArrayOf(on, p.muted))
        when (button) {
            is android.widget.RadioButton -> button.buttonTintList = marks
            is android.widget.Switch -> {
                button.thumbTintList = marks
                button.trackTintList = ColorStateList(arrayOf(checked, intArrayOf()), intArrayOf(withAlpha(on, 0x66), withAlpha(p.muted, 0x40)))
            }
        }
        floor(button)
    }

    /** The accent as text on [ground] if it has 4.5 to 1 there, else the plain text colour. */
    fun textOn(p: Palette, ground: Int): Int =
        if (PaletteGenerator.contrast(p.accent, ground) >= PaletteGenerator.TEXT) p.accent
        else if (PaletteGenerator.contrast(p.onSurface, ground) >= PaletteGenerator.TEXT) p.onSurface
        else if (PaletteGenerator.contrast(0xFF000000.toInt(), ground) >= PaletteGenerator.contrast(0xFFFFFFFF.toInt(), ground)) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()

    /**
     * [content] under a touch ripple in the accent: the press shows on it and a focused view (keyboard, switch access)
     * shows a visible highlight, which the platform default does not give on every surface. A null [content] gets a bounded ripple.
     */
    fun ripple(content: android.graphics.drawable.Drawable?, p: Palette): RippleDrawable =
        RippleDrawable(ColorStateList.valueOf(withAlpha(p.accent, 0x40)), content, if (content == null) ColorDrawable(0xFF000000.toInt()) else null)

    /** A button that is one of a few choices: the chosen one filled and bold, the others outlined, and the state said in words too. */
    fun choice(button: Button, chosen: Boolean, p: Palette) {
        if (chosen) {
            filled(button, p)
        } else {
            val outline = shape(button.context, p.surface, p.outline)
            button.background = RippleDrawable(ColorStateList.valueOf(withAlpha(p.accent, 0x30)), outline, null)
            button.setTextColor(p.onSurface)
        }
        button.typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, if (chosen) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        if (android.os.Build.VERSION.SDK_INT >= 30) button.stateDescription = if (chosen) "Selected" else "Not selected"
    }

    /** A button is at least 48 dp each way and its text at least 12 sp. */
    private fun floor(button: Button) {
        val touch = button.resources.getDimensionPixelSize(R.dimen.touch_min)
        button.minHeight = Math.max(button.minHeight, touch)
        button.minimumHeight = Math.max(button.minimumHeight, touch)
        val smallest = sp(button.context, 12f)
        if (button.textSize < smallest) button.setTextSize(TypedValue.COMPLEX_UNIT_PX, smallest)
    }

    /** A line of words in the type scale. */
    fun label(context: Context, text: CharSequence, appearance: Int = R.style.TextAppearance_App_Body) = TextView(context).apply {
        setTextAppearance(appearance)
        this.text = text
    }

    /** The label of [field]: words that stay when the owner types (a hint does not), which a screen reader reads as the field's name. */
    fun fieldLabel(context: Context, text: CharSequence, field: View) = label(context, text, R.style.TextAppearance_App_Secondary).apply {
        if (field.id == View.NO_ID) field.id = View.generateViewId()
        labelFor = field.id
    }

    /** [field] under its label, as one view: for a dialog, which takes one. */
    fun labelled(context: Context, text: CharSequence, field: View): View = android.widget.LinearLayout(context).apply {
        orientation = android.widget.LinearLayout.VERTICAL
        addView(fieldLabel(context, text, field))
        addView(field)
    }

    /** A code to be typed on another device: large, selectable, wrapping. */
    fun code(context: Context, id: Int, text: CharSequence) = label(context, text, R.style.TextAppearance_App_Code).apply {
        this.id = id
        setTextIsSelectable(true)
        // A long code on a large font goes onto a second line, where a single line would be cut.
        setHorizontallyScrolling(false)
    }

    /** The views one under the other with room between them, buttons across the width, all on the owner's palette; the first button is the filled one unless [firstIsPrimary] is false. */
    fun form(context: Context, views: List<View>, firstIsPrimary: Boolean = true): View {
        val look = Look.of(context)
        val gap = space(context, R.dimen.space_m)
        val column = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val side = space(context, R.dimen.space_l)
            setPadding(side, side, side, side)
            // One filled action: the first button, if it is the main one; the others sit beside it, tonal.
            val primary = if (firstIsPrimary) views.firstOrNull { it is Button } else null
            for (view in views) {
                if (view is Button) look.paint(view, if (view === primary) Look.Kind.FILLED else Look.Kind.TONAL)
                addView(view, android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = gap })
            }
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
}

/** Shows the dialog on the owner's palette, dismissed with its screen. The framework makes its views through the screen's inflater, so they are painted as made. */
internal fun AlertDialog.Builder.showThemed(): AlertDialog = Look.of(context).show(create())
