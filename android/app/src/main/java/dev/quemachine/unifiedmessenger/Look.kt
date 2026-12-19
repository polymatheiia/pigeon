package dev.quemachine.unifiedmessenger

import android.app.Activity
import android.content.Context
import android.content.res.Configuration

/**
 * The owner's look as one screen sees it: the palette it draws with and whether it is dark. A screen has one (its
 * [ThemedActivity.look]); a context that is not a screen gets a plain one. The companion applies the owner's theme
 * override and text size to a screen's resources, before the screen inflates anything.
 */
class Look private constructor(private val context: Context) {
    /** True when this screen is drawn in the dark theme (the owner's choice, else the system's). */
    val dark: Boolean
        get() = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES

    /** The palette as drawn: the saved accent, with the network colours if they are on. */
    val palette: Palette get() = LookChoices.resolved(AppSettings(context), dark)

    companion object {
        /** The look of the screen [context] belongs to, through the wrappers a dialog builder puts around it. */
        fun of(context: Context): Look = Ui.activityOf(context)?.look ?: Look(context)

        internal fun of(activity: ThemedActivity) = Look(activity)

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
}

/** Every screen of the app, so that each one starts with the look the owner chose. */
open class ThemedActivity : Activity() {
    /** True for a screen that shows a code, a passphrase or the log: it stays out of screenshots and the recent-apps card. */
    protected open val secure: Boolean get() = false

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        if (secure) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        super.onCreate(savedInstanceState)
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

    /** Whatever a layout or a screen puts up, its buttons are on the owner's accent. */
    override fun onContentChanged() {
        super.onContentChanged()
        Ui.restyle(window.decorView, look.palette)
    }
}
