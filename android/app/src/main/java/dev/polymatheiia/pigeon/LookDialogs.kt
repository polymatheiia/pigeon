package dev.polymatheiia.pigeon

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

// What a screen's Look does for dialogs and for the configuration the screens run with: moved out of Look.kt, called as before.

/**
 * A view of a dialog on the palette: buttons as text on the dialog's surface, words in the text colour, a list's rows a
 * finger high. The rows, the message and the title ([isTitle]) are centred, as the buttons are (see [show]).
 */
internal fun Look.paintInDialog(view: View, parent: View?, isTitle: Boolean = false) {
    val p = palette
    val touch = context.resources.getDimensionPixelSize(R.dimen.touch_min)
    when {
        view is Button -> {
            paint(view, Look.Kind.TEXT, p.surfaceContainerHigh)
            view.minHeight = touch
        }
        view is EditText -> {
            view.setTextColor(p.onSurface)
            view.setHintTextColor(p.muted)
        }
        view is TextView -> {
            view.setTextColor(p.onSurface)
            (view as? android.widget.CheckedTextView)?.checkMarkTintList = ColorStateList.valueOf(p.accent)
            if (parent is AbsListView) view.minimumHeight = touch
            if (isTitle || parent is AbsListView || view.id == android.R.id.message) centreWords(view)
        }
    }
}

/** Centres the words of [view] in the whole of it: what stands before them (a box to tick, an icon) gets as much room after them. */
internal fun centreWords(view: TextView) {
    view.textAlignment = View.TEXT_ALIGNMENT_CENTER
    // Counted here: compoundPaddingStart leaves the drawable out until the view has been laid out.
    val before = view.compoundDrawablesRelative[0]?.let { it.bounds.width() + view.compoundDrawablePadding } ?: 0
    view.setPaddingRelative(view.paddingStart, view.paddingTop, maxOf(view.paddingEnd, view.paddingStart + before), view.paddingBottom)
}

/** The dialog's buttons as one group in the middle. The framework puts them at the end again when it stacks them, so this looks after each layout. */
private fun centreButtons(dialog: AlertDialog) {
    val bar = dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.parent as? LinearLayout ?: return
    fun centre() {
        // The empty view between the buttons is what pushes them apart.
        for (i in 0 until bar.childCount) bar.getChildAt(i).let { if (it !is Button && it.visibility != View.GONE) it.visibility = View.GONE }
        if (bar.gravity and Gravity.HORIZONTAL_GRAVITY_MASK != Gravity.CENTER_HORIZONTAL) bar.gravity = Gravity.CENTER
    }
    // The same room on both sides, so that they stay in the middle when they are stacked.
    val apart = bar.resources.getDimensionPixelSize(R.dimen.space_s)
    for (i in 0 until bar.childCount) (bar.getChildAt(i) as? Button)?.let { button ->
        button.layoutParams = (button.layoutParams as LinearLayout.LayoutParams).apply { marginStart = apart; marginEnd = apart }
    }
    centre()
    bar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> bar.post { centre() } }
}

/** Views a screen builds in code for a dialog are not inflated, so the screen has them put on the palette once, as built. */
fun Look.paintDialogContent(root: View) {
    paintInDialog(root, root.parent as? View)
    if (root is ViewGroup) for (i in 0 until root.childCount) paintDialogContent(root.getChildAt(i))
}

/** Shows the dialog on the palette: its surface is the palette's, and it is dismissed with its screen. */
fun Look.show(dialog: AlertDialog): AlertDialog {
    dialog.window?.setBackgroundDrawable(GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = context.resources.getDimension(R.dimen.radius_l)
        setColor(palette.surfaceContainerHigh)
    })
    // A dialog left open when its screen goes would sit on a dead window.
    val screen = Ui.activityOf(context)
    screen?.track(dialog)
    dialog.show()
    screen?.fitToLock(dialog)
    centreButtons(dialog)
    return dialog
}

/** The configuration the screens run with: the system's, with the theme and text size the owner chose. */
fun Look.Companion.configure(system: Configuration, settings: AppSettings): Configuration = Configuration(system).apply {
    val night = when (settings.theme) {
        ThemeChoice.SYSTEM -> null
        ThemeChoice.LIGHT -> Configuration.UI_MODE_NIGHT_NO
        ThemeChoice.DARK -> Configuration.UI_MODE_NIGHT_YES
    }
    if (night != null) uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
    fontScale = system.fontScale * settings.textPercent / 100f
}

fun Look.Companion.wrap(base: Context): Context {
    val settings = AppSettings(base)
    if (settings.theme == ThemeChoice.SYSTEM && settings.textPercent == 100) return base
    return base.createConfigurationContext(configure(base.resources.configuration, settings))
}
