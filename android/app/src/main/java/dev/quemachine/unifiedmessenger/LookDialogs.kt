package dev.quemachine.unifiedmessenger

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.Button
import android.widget.EditText
import android.widget.TextView

// What a screen's Look does for dialogs and for the configuration the screens run with: moved out of Look.kt, called as before.

/** A view of a dialog on the palette: buttons as text on the dialog's surface, words in the text colour, a list's rows a finger high. */
internal fun Look.paintInDialog(view: View, parent: View?) {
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
        }
    }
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
    Ui.activityOf(context)?.track(dialog)
    dialog.show()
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
