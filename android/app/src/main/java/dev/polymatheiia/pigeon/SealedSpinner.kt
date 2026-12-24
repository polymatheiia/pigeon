package dev.polymatheiia.pigeon

import android.app.AlertDialog
import android.content.Context
import android.util.AttributeSet
import android.view.accessibility.AccessibilityEvent
import android.widget.ListAdapter
import android.widget.Spinner

/**
 * A spinner whose list is a dialog of the screen. The list of a plain spinner is a window of its own that the app cannot
 * seal (see [seal]): assistants would read what is in it. Use it with `android:spinnerMode="dialog"`, which also stops a
 * drag from opening the plain list.
 */
class SealedSpinner(context: Context, attrs: AttributeSet) : Spinner(context, attrs) {
    override fun performClick(): Boolean {
        val choices = adapter as? ListAdapter ?: return true
        sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_CLICKED)
        AlertDialog.Builder(context)
            .setSingleChoiceItems(choices, selectedItemPosition) { dialog, which ->
                setSelection(which)
                dialog.dismiss()
            }
            .showThemed()
        return true
    }
}
