package dev.quemachine.unifiedmessenger

import android.app.Activity
import android.content.Context
import android.app.AlertDialog
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.Button
import android.widget.EditText
import android.widget.TextView

/** Every screen of the app, so that each one starts with the look the owner chose. */
open class ThemedActivity : Activity() {
    /** True for a screen that shows a code, a passphrase or the log: it stays out of screenshots and the recent-apps card. */
    protected open val secure: Boolean get() = false

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        layoutInflater.factory2 = look.factory
        if (secure) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
    }

    /**
     * Keeps [view]'s content clear of the system bars, the keyboard and a display cutout (a notch in landscape).
     * One place for every screen; before API 30 the window fits itself.
     */
    protected fun fitSystemBars(view: View) {
        if (android.os.Build.VERSION.SDK_INT < 30) return
        view.setOnApplyWindowInsetsListener { target, insets ->
            val types = android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.ime() or android.view.WindowInsets.Type.displayCutout()
            val used = insets.getInsets(types)
            target.setPadding(used.left, used.top, used.right, used.bottom)
            android.view.WindowInsets.CONSUMED
        }
    }

    /** What this screen draws with; one for the screen's life. */
    val look: Look by lazy { Look.of(this) }

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(Look.wrap(base))
    }

    private val dialogs = mutableListOf<android.app.Dialog>()

    /** A dialog of this screen: dismissed when the screen is destroyed, so none is left on a dead window. */
    fun track(dialog: android.app.Dialog) {
        dialogs.removeAll { !it.isShowing }
        dialogs.add(dialog)
    }

    override fun onDestroy() {
        for (dialog in dialogs.toList()) runCatching { dialog.dismiss() }
        dialogs.clear()
        super.onDestroy()
    }
}
