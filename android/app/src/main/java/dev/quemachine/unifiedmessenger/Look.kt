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

    /** What a button is: filled with the accent (one for a screen), tonal (the rest), text only, or left alone because its screen paints it. */
    enum class Kind { FILLED, TEXT, KEEP, TONAL }

    private class Paint(val kind: Kind, val ground: Int?)

    /** The buttons this screen has painted and how, so a new accent can reach them. Weak: a recycled row is not kept alive. */
    private val painted = java.util.WeakHashMap<Button, Paint>()

    /** Paints [button] as [kind] on the palette and remembers it. A text button sits on [ground] (the surface by default). */
    fun <B : Button> paint(button: B, kind: Kind, ground: Int? = null): B {
        val how = Paint(kind, ground)
        painted[button] = how
        apply(button, how)
        return button
    }

    private fun apply(button: Button, how: Paint) {
        when (how.kind) {
            Kind.FILLED -> Ui.filled(button, palette)
            Kind.TEXT -> Ui.text(button, palette, how.ground ?: palette.surface)
            Kind.KEEP -> {}
            Kind.TONAL -> Ui.tonal(button, palette)
        }
    }

    /** A new button of this screen, painted as [kind]. */
    fun button(kind: Kind = Kind.FILLED, ground: Int? = null) = paint(Button(context), kind, ground)

    /** How [button] was painted here, or null if it was not. */
    fun kindOf(button: Button): Kind? = painted[button]?.kind

    /** One of a few choices (see [Ui.choice]); its screen keeps it painted as the choice changes. */
    fun choice(button: Button, chosen: Boolean) {
        Ui.choice(button, chosen, palette)
        painted[button] = Paint(Kind.KEEP, null)
    }

    /** The accent changed: every button this screen has painted takes it at once. */
    fun refresh() {
        for ((button, how) in painted.entries.map { it.key to it.value }) apply(button, how)
    }

    /**
     * The layout inflater of this screen: a button takes its kind from the style's lookKind as it is made, and in a
     * dialog (a floating window, which the framework inflates with this same inflater) every button, text and field
     * is made on the palette, the rows of a list too as they are made.
     */
    internal val factory = object : LayoutInflater.Factory2 {
        override fun onCreateView(parent: View?, name: String, context: Context, attrs: AttributeSet): View? {
            if (floating(context)) {
                val made: View = when (name) {
                    "Button" -> Button(context, attrs)
                    "TextView" -> TextView(context, attrs)
                    "EditText" -> EditText(context, attrs)
                    "CheckedTextView" -> android.widget.CheckedTextView(context, attrs)
                    // The dialog's title is a class of the framework's own.
                    TITLE -> LayoutInflater.from(context).createView(context, name, null, attrs) ?: return null
                    else -> return null
                }
                paintInDialog(made, parent)
                return made
            }
            if (name != "Button") return null
            val styled = context.obtainStyledAttributes(attrs, R.styleable.Look, android.R.attr.buttonStyle, 0)
            val kind = Kind.entries[styled.getInt(R.styleable.Look_lookKind, Kind.FILLED.ordinal)]
            styled.recycle()
            return paint(Button(context, attrs), kind)
        }

        override fun onCreateView(name: String, context: Context, attrs: AttributeSet): View? = onCreateView(null, name, context, attrs)
    }

    private fun floating(context: Context): Boolean {
        val styled = context.theme.obtainStyledAttributes(intArrayOf(android.R.attr.windowIsFloating))
        return styled.getBoolean(0, false).also { styled.recycle() }
    }

    /** A view of a dialog on the palette: buttons as text on the dialog's surface, words in the text colour, a list's rows a finger high. */
    private fun paintInDialog(view: View, parent: View?) {
        val p = palette
        val touch = context.resources.getDimensionPixelSize(R.dimen.touch_min)
        when {
            view is Button -> {
                paint(view, Kind.TEXT, p.surfaceContainerHigh)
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
    fun paintDialogContent(root: View) {
        paintInDialog(root, root.parent as? View)
        if (root is ViewGroup) for (i in 0 until root.childCount) paintDialogContent(root.getChildAt(i))
    }

    /** Shows the dialog on the palette: its surface is the palette's, and it is dismissed with its screen. */
    fun show(dialog: AlertDialog): AlertDialog {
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

    companion object {
        private const val TITLE = "com.android.internal.widget.DialogTitle"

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
