package dev.quemachine.unifiedmessenger

import android.app.Activity
import android.content.Context
import android.content.res.Configuration

/** Applies the owner's theme override and text size to a screen's resources, before it inflates anything. */
object Look {
    /** The configuration the screens run with: the system's, with the theme and text size the owner chose. */
    fun configure(system: Configuration, settings: AppSettings): Configuration = Configuration(system).apply {
        val night = when (settings.theme) {
            ThemeChoice.SYSTEM -> null
            ThemeChoice.LIGHT -> Configuration.UI_MODE_NIGHT_NO
            ThemeChoice.DARK -> Configuration.UI_MODE_NIGHT_YES
        }
        if (night != null) uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
        fontScale = system.fontScale * settings.textPercent / 100f
    }

    fun wrap(base: Context): Context {
        val settings = AppSettings(base)
        if (settings.theme == ThemeChoice.SYSTEM && settings.textPercent == 100) return base
        return base.createConfigurationContext(configure(base.resources.configuration, settings))
    }
}

/** Every screen of the app, so that each one starts with the look the owner chose. */
open class ThemedActivity : Activity() {
    /** True for a screen that shows a code, a passphrase or the log: it stays out of screenshots and the recent-apps card. */
    protected open val secure: Boolean get() = false

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        if (secure) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
    }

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

    /** Whatever a layout or a screen puts up, its buttons are on the owner's accent. */
    override fun onContentChanged() {
        super.onContentChanged()
        Ui.restyle(window.decorView, Ui.palette(this))
    }
}
