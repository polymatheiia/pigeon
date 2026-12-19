package dev.quemachine.unifiedmessenger

import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import org.junit.Assert.assertEquals

/** What every screen has to satisfy: the floors of the UI plan, checked on the views as drawn. */
object ScreenRules {
    fun views(view: View): List<View> =
        listOf(view) + if (view is ViewGroup) (0 until view.childCount).flatMap { views(view.getChildAt(it)) } else emptyList()

    /** The fill of a filled button when enabled, or null if it has none (text, outline or a plain drawable). */
    fun fillOf(button: Button): Int? {
        val states = ((button.background as? RippleDrawable)?.getDrawable(0) as? StateListDrawable) ?: return null
        states.state = intArrayOf(android.R.attr.state_enabled)
        return (states.current as? GradientDrawable)?.color?.defaultColor
    }

    /** The problems found: text under 12 sp, buttons under 48 dp, button text under 4.5 to 1 on its fill. */
    fun problems(root: View): List<String> {
        val metrics = root.resources.displayMetrics
        val floor = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, metrics) - 0.5f
        val touch = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 48f, metrics) - 1f
        val found = mutableListOf<String>()
        for (view in views(root)) {
            if (!view.isShown) continue
            val name = "${view.javaClass.simpleName}#${view.resources.runCatching { getResourceEntryName(view.id) }.getOrDefault(view.id.toString())}"
            if (view is TextView && view.textSize < floor) found += "$name text ${view.textSize}px is under 12sp"
            if ((view is Button || view is ImageButton) && view.height < touch) found += "$name is ${view.height}px tall, under 48dp"
            if ((view is Button || view is ImageButton) && view.width < touch) found += "$name is ${view.width}px wide, under 48dp"
            if (view is Button) {
                val fill = fillOf(view)
                if (fill != null) {
                    val text = view.textColors.getColorForState(intArrayOf(android.R.attr.state_enabled), view.currentTextColor)
                    val contrast = PaletteGenerator.contrast(text, fill)
                    if (contrast < PaletteGenerator.TEXT) found += "$name text on its fill is $contrast to 1"
                }
            }
        }
        return found
    }

    fun check(root: View) = assertEquals("", problems(root).joinToString("; "))
}
