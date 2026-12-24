package dev.polymatheiia.pigeon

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
        applySecure()
        super.onCreate(savedInstanceState)
    }

    /** False for the one screen that comes over the phone's own lock, a ringing call: it stays usable while the app is locked. */
    protected open val guarded: Boolean get() = true

    private var cover: View? = null
    private var inFront = false

    private val sealed: Boolean get() = secure || AppLock.hides(this)

    private fun applySecure() = window.seal(sealed)

    // FLAG_SECURE keeps the picture and the views from the assistant; these keep what the activity itself would add,
    // such as the address of the chat that it was opened with.
    override fun onProvideAssistData(data: android.os.Bundle) {
        super.onProvideAssistData(data)
        if (sealed) data.clear()
    }

    override fun onProvideAssistContent(outContent: android.app.assist.AssistContent) {
        super.onProvideAssistContent(outContent)
        if (!sealed) return
        outContent.intent = null
        outContent.webUri = null
        outContent.clipData = null
    }

    override fun onStart() {
        super.onStart()
        if (guarded) AppLock.started(this)
        // Before the first frame: nothing of the screen is seen.
        applyLock()
    }

    override fun onResume() {
        super.onResume()
        inFront = true
        if (guarded && AppLock.locked(this)) AppLock.askOnce(this)
    }

    override fun onPause() {
        inFront = false
        super.onPause()
    }

    override fun onStop() {
        super.onStop()
        if (guarded) AppLock.stopped(this, isChangingConfigurations)
    }

    internal fun lockChanged() {
        val was = cover != null
        applyLock()
        if (was && cover == null && inFront) onUnlocked()
    }

    /** The owner is known, on the screen in front: what a locked screen did not do is done now. */
    protected open fun onUnlocked() {}

    private fun applyLock() {
        applySecure()
        val locked = guarded && AppLock.locked(this)
        cover?.let { (it.parent as? ViewGroup)?.removeView(it) }
        cover = null
        // Hidden and not only covered: neither a screen reader nor the keyboard reaches it.
        findViewById<View>(android.R.id.content)?.visibility = if (locked) View.INVISIBLE else View.VISIBLE
        if (locked) {
            cover = lockCover(this).also {
                window.addContentViewOver(it)
                fitSystemBars(it)
            }
        }
        dialogs.toList().forEach(::fitToLock)
    }

    private fun android.view.Window.addContentViewOver(view: View) =
        (decorView as ViewGroup).addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

    /** A dialog is a window of its own, over the cover: it is away while the app is locked. */
    internal fun fitToLock(dialog: android.app.Dialog) {
        dialog.window?.seal(sealed)
        if (cover != null) {
            if (dialog.isShowing) {
                dialog.hide()
                away += dialog
            }
        } else if (away.remove(dialog)) {
            dialog.show()
        }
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

    /** Those the lock took away: Android says of a hidden dialog that it is not showing, as of one that is gone. */
    private val away = mutableSetOf<android.app.Dialog>()

    /** A dialog of this screen: dismissed when the screen is destroyed, so none is left on a dead window. */
    fun track(dialog: android.app.Dialog) {
        dialogs.removeAll { !it.isShowing && it !in away }
        dialogs.add(dialog)
    }

    /** Shows a dialog of this screen: tracked, and sealed from its first frame. */
    fun showTracked(dialog: android.app.Dialog) {
        track(dialog)
        dialog.window?.seal(sealed)
        dialog.show()
        fitToLock(dialog)
    }

    override fun onDestroy() {
        for (dialog in dialogs.toList()) runCatching { dialog.dismiss() }
        dialogs.clear()
        away.clear()
        super.onDestroy()
    }
}
