package dev.polymatheiia.pigeon

import android.content.Context
import android.text.TextUtils
import android.util.AttributeSet
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView

/**
 * A title or a name on one line, which scrolls slowly along it a few times when it is too long to fit. When the owner
 * turned system animations off it stands still instead, on as many lines as its layout allows (maxLines), and what
 * does not fit is cut with an ellipsis.
 */
class SlowLine @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : TextView(context, attrs) {
    /** How many lines it may take when it does not scroll. */
    var stillLines = maxLines.coerceIn(1, 2)
        set(value) {
            field = value
            settle()
        }

    init {
        marqueeRepeatLimit = 3
        settle()
    }

    /** Looked at again whenever it is put on a screen: the setting may have changed since. */
    override fun onAttachedToWindow() {
        settle()
        super.onAttachedToWindow()
    }

    private fun settle() {
        val still = Motion.reduced(context)
        val lines = if (still) stillLines else 1
        val cut = if (still) TextUtils.TruncateAt.END else TextUtils.TruncateAt.MARQUEE
        if (maxLines == lines && ellipsize == cut) return
        isSingleLine = lines == 1
        maxLines = lines
        ellipsize = cut
    }

    /** The framework scrolls only text that has the focus, and only one view can have it. Being selected would do too, but a screen reader says that. */
    override fun isFocused() = true

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isFocused = hasFocus()
    }

    /** A row is painted again with every change of the list: the same name goes on scrolling and does not start over. */
    override fun setText(text: CharSequence?, type: BufferType?) {
        if (text is String && layout != null && text == this.text) return
        super.setText(text, type)
    }
}
