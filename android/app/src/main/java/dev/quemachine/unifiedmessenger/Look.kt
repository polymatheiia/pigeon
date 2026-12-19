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

    /** What a button is: filled with the accent, text only, or left alone because its screen paints it. */
    enum class Kind { FILLED, TEXT, KEEP }

    private class Paint(val kind: Kind, val ground: Int?)

    /** The buttons this screen has painted and how, so a new accent can reach them. Weak: a recycled row is not kept alive. */
    private val painted = java.util.WeakHashMap<android.widget.Button, Paint>()

    /** Paints [button] as [kind] on the palette and remembers it. A text button sits on [ground] (the surface by default). */
    fun <B : android.widget.Button> paint(button: B, kind: Kind, ground: Int? = null): B {
        val how = Paint(kind, ground)
        painted[button] = how
        apply(button, how)
        return button
    }

    private fun apply(button: android.widget.Button, how: Paint) {
        when (how.kind) {
            Kind.FILLED -> Ui.filled(button, palette)
            Kind.TEXT -> Ui.text(button, palette, how.ground ?: palette.surface)
            Kind.KEEP -> {}
        }
    }

    /** A new button of this screen, painted as [kind]. */
    fun button(kind: Kind = Kind.FILLED, ground: Int? = null) = paint(android.widget.Button(context), kind, ground)

    /** How [button] was painted here, or null if it was not. */
    fun kindOf(button: android.widget.Button): Kind? = painted[button]?.kind

    /** One of a few choices (see [Ui.choice]); its screen keeps it painted as the choice changes. */
    fun choice(button: android.widget.Button, chosen: Boolean) {
        Ui.choice(button, chosen, palette)
        painted[button] = Paint(Kind.KEEP, null)
    }

    /** The accent changed: every button this screen has painted takes it at once. */
    fun refresh() {
        for ((button, how) in painted.entries.map { it.key to it.value }) apply(button, how)
    }

    /** Puts a button on the palette the way its layout says (the style's lookKind) as the layout inflater makes it. */
    internal val factory = object : android.view.LayoutInflater.Factory2 {
        override fun onCreateView(parent: android.view.View?, name: String, context: Context, attrs: android.util.AttributeSet): android.view.View? {
            if (name != "Button" || floating(context)) return null
            val styled = context.obtainStyledAttributes(attrs, R.styleable.Look, android.R.attr.buttonStyle, 0)
            val kind = Kind.entries[styled.getInt(R.styleable.Look_lookKind, Kind.FILLED.ordinal)]
            styled.recycle()
            return paint(android.widget.Button(context, attrs), kind)
        }

        override fun onCreateView(name: String, context: Context, attrs: android.util.AttributeSet): android.view.View? = onCreateView(null, name, context, attrs)
    }

    private fun floating(context: Context): Boolean = false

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
        layoutInflater.factory2 = look.factory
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
}
