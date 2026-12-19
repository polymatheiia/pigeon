package dev.quemachine.unifiedmessenger

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import kotlin.concurrent.thread

private const val PICK_PICTURE = 72

/**
 * How the app looks: theme, accent, network colours, text size, bubble corners, list density, chat background and
 * launcher icon. Each choice is saved at once. A colour that would not stay readable is not saved, and the screen
 * says why. Built in code from the tokens: sizes are dimens (so they follow the font size), text uses the type scale.
 */
class SettingsActivity : ThemedActivity() {
    private lateinit var settings: AppSettings
    private val dark get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val palette get() = LookChoices.resolved(settings, dark)

    private lateinit var accentPreview: TextView
    private lateinit var accentNote: TextView
    private lateinit var bubblePreview: TextView
    private lateinit var backgroundPreview: FrameLayout
    private lateinit var previewPicture: ImageView
    private lateinit var previewScrim: View
    private lateinit var previewText: TextView
    private lateinit var colourGroup: LinearLayout
    private lateinit var pictureGroup: LinearLayout
    private lateinit var coverNote: TextView
    private lateinit var backgroundNote: TextView
    private lateinit var dim: SeekBar
    private val networkNotes = mutableMapOf<String, TextView>()
    private val networkMarks = mutableMapOf<String, TextView>()

    private fun px(dimen: Int) = resources.getDimensionPixelSize(dimen)
    private fun dp(value: Int) = Math.round(value * resources.displayMetrics.density)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        settings = AppSettings(this)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = px(R.dimen.space_l)
            setPadding(pad, pad, pad, pad)
        }
        text(column, "Settings", R.style.TextAppearance_App_Title).isAccessibilityHeading = true

        section(column, "Theme")
        radios(column, ThemeChoice.entries.map { it.label }, settings.theme.ordinal) {
            settings.theme = ThemeChoice.entries[it]
            recreate()
        }.id = R.id.settings_theme

        section(column, "Accent colour")
        buildAccent(column)

        section(column, "Network colours")
        buildNetworks(column)

        section(column, "Text size")
        text(column, "Follows the system text size, scaled by this.", R.style.TextAppearance_App_Secondary)
        radios(column, AppSettings.TEXT_PERCENTS.map { "$it percent" }, AppSettings.TEXT_PERCENTS.indexOf(settings.textPercent)) {
            settings.textPercent = AppSettings.TEXT_PERCENTS[it]
            recreate()
        }

        section(column, "Message bubbles")
        buildBubbles(column)

        section(column, "List density")
        radios(column, Density.entries.map { it.label }, settings.density.ordinal) { settings.density = Density.entries[it] }

        section(column, "Chat background")
        buildBackground(column)

        section(column, "Notifications")
        text(column, "Off: while the phone is locked, a notification says only that a message came. On: it shows the sender and the text.", R.style.TextAppearance_App_Secondary)
        Switch(this).also {
            it.id = R.id.settings_lock_text
            it.text = "Show message text on the lock screen"
            it.setTextAppearance(R.style.TextAppearance_App_Body)
            it.minHeight = px(R.dimen.touch_min)
            it.isChecked = settings.lockScreenText
            it.setOnCheckedChangeListener { _, on -> settings.lockScreenText = on }
            column.addView(it)
        }

        section(column, "App icon")
        text(column, "Changes the launcher icon. Some launchers take a moment to show it.", R.style.TextAppearance_App_Secondary)
        radios(column, AppIcon.entries.map { it.label }, settings.icon.ordinal) {
            settings.icon = AppIcon.entries[it]
            AppIcons.apply(this, settings.icon)
        }

        setContentView(ScrollView(this).apply {
            addView(column)
            if (Build.VERSION.SDK_INT >= 30) {
                setOnApplyWindowInsetsListener { view, insets ->
                    val used = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                    view.setPadding(used.left, used.top, used.right, used.bottom)
                    WindowInsets.CONSUMED
                }
            }
        })
        showAccent(settings.accent)
        showBackground()
        refreshNetworks()
    }

    // ---- building blocks -------------------------------------------------------------------------------------

    private fun text(parent: ViewGroup, value: String, appearance: Int = R.style.TextAppearance_App_Body) =
        TextView(this).also {
            it.text = value
            it.setTextAppearance(appearance)
            it.setPadding(0, px(R.dimen.space_xs), 0, px(R.dimen.space_xs))
            parent.addView(it)
        }

    private fun section(parent: ViewGroup, title: String) {
        text(parent, title, R.style.TextAppearance_App_Heading).apply {
            isAccessibilityHeading = true
            setPadding(0, px(R.dimen.space_xl), 0, px(R.dimen.space_s))
        }
    }

    private fun button(parent: ViewGroup, label: String, id: Int = 0, description: String? = null, onClick: () -> Unit) =
        Button(this).also {
            it.text = label
            if (id != 0) it.id = id
            description?.let { d -> it.contentDescription = d }
            it.setOnClickListener { onClick() }
            parent.addView(it)
        }

    private fun field(parent: ViewGroup, id: Int, hint: String, value: String) =
        EditText(this).also {
            it.id = id
            it.hint = hint
            it.contentDescription = hint
            it.setText(value)
            it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            it.setSingleLine()
            parent.addView(it)
        }

    private fun note(parent: ViewGroup, id: Int) = text(parent, "", R.style.TextAppearance_App_Secondary).also {
        it.id = id
        it.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }

    /** One choice out of several. Each is a row at least 48 dp high; the chosen one is marked by more than colour. */
    private fun radios(parent: ViewGroup, labels: List<String>, selected: Int, onPick: (Int) -> Unit): RadioGroup =
        RadioGroup(this).also { group ->
            labels.forEachIndexed { index, label ->
                group.addView(
                    RadioButton(this).also {
                        it.id = View.generateViewId()
                        it.text = label
                        it.setTextAppearance(R.style.TextAppearance_App_Body)
                        it.minHeight = px(R.dimen.touch_min)
                        it.minimumHeight = px(R.dimen.touch_min)
                        it.isChecked = index == selected
                        it.setOnClickListener { onPick(index) }
                    },
                )
            }
            group.contentDescription = null
            parent.addView(group)
        }

    private fun bubble(view: TextView, background: Int, foreground: Int, radiusDp: Int) {
        view.background = GradientDrawable().apply {
            setColor(background)
            cornerRadius = dp(radiusDp).toFloat()
        }
        view.setTextColor(foreground)
        val pad = px(R.dimen.space_m)
        view.setPadding(pad, pad, pad, pad)
    }

    // ---- accent -----------------------------------------------------------------------------------------------

    private fun buildAccent(column: LinearLayout) {
        text(column, "One colour drives the rest. It is checked in the light and the dark theme; a colour that cannot be read in both is not used.", R.style.TextAppearance_App_Secondary)
        val presets = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val scroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            // The preset that is cut by the edge says there are more.
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(px(R.dimen.space_xl))
            addView(presets)
        }
        for ((name, colour) in ACCENT_PRESETS) {
            button(presets, name, description = "Use $name as the accent colour") { tryAccent(colour, fromField = false) }
        }
        column.addView(scroll)
        val hex = field(column, R.id.settings_accent_hex, "Accent colour as hex, like #2F5DA8", colourText(settings.accent))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        button(row, "Use this colour", R.id.settings_accent_apply) {
            val colour = parseColour(hex.text.toString())
            if (colour == null) showAccentNote("Type six hex digits, like #2F5DA8.") else tryAccent(colour, fromField = true)
        }
        button(row, "Reset", R.id.settings_accent_reset) { tryAccent(PaletteGenerator.DEFAULT_ACCENT, fromField = false) }
        column.addView(row)
        accentNote = note(column, R.id.settings_accent_note)
        accentPreview = text(column, "").also { it.id = R.id.settings_accent_preview }
    }

    private fun tryAccent(colour: Int, fromField: Boolean) {
        when (val check = LookChoices.checkAccent(colour)) {
            is AccentCheck.Refused -> {
                // Nothing is saved, and the preview keeps showing what is in use.
                showAccentNote("Not used. ${check.reason}")
            }
            is AccentCheck.Ok -> {
                settings.accent = colour
                findViewById<EditText>(R.id.settings_accent_hex).setText(colourText(colour))
                showAccentNote(if (check.adjusted) "Saved. It is lightened or darkened a little in one theme to stay readable." else "Saved.")
                showAccent(colour)
                // The buttons on this screen take the new accent at once.
                Ui.restyle(window.decorView, Ui.palette(this))
                refreshNetworks()
                showBackground()
            }
        }
    }

    private fun showAccentNote(message: String) {
        accentNote.text = message
    }

    private fun showAccent(accent: Int) {
        val check = LookChoices.checkAccent(accent) as? AccentCheck.Ok ?: return
        val shown = if (dark) check.dark else check.light
        accentPreview.text = "Preview in the ${if (dark) "dark" else "light"} theme: this is how an outgoing message looks."
        bubble(accentPreview, shown.bubbleOut, shown.onBubbleOut, settings.bubbleRadiusDp)
        accentPreview.contentDescription = accentPreview.text
        showBubble()
    }

    // ---- networks ---------------------------------------------------------------------------------------------

    private fun buildNetworks(column: LinearLayout) {
        text(column, "Off: every network uses the accent and is told apart by its letter and name. On: each network can have its own colour.", R.style.TextAppearance_App_Secondary)
        Switch(this).also {
            it.id = R.id.settings_network_colours
            it.text = "Use a colour for each network"
            it.setTextAppearance(R.style.TextAppearance_App_Body)
            it.minHeight = px(R.dimen.touch_min)
            it.isChecked = settings.networkColours
            it.setOnCheckedChangeListener { _, on ->
                settings.networkColours = on
                refreshNetworks()
            }
            column.addView(it)
        }
        for (network in AppSettings.NETWORKS) {
            val label = networkLabel(network)
            networkMarks[network] = text(column, "${LookChoices.MARKS[network]}  $label", R.style.TextAppearance_App_Heading)
            field(
                column, networkId(network, "hex"), "$label colour as hex, like #1D668B",
                settings.networkColour(network)?.let(::colourText) ?: "",
            )
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            button(row, "Set", networkId(network, "set"), description = "Set the $label colour") {
                val colour = parseColour(findViewById<EditText>(networkId(network, "hex")).text.toString())
                if (colour == null) {
                    networkNotes[network]!!.text = "Type six hex digits, like #1D668B."
                } else {
                    when (val check = LookChoices.checkNetwork(network, colour, settings.accent)) {
                        is NetworkCheck.Refused -> networkNotes[network]!!.text = "Not used. ${check.reason}"
                        is NetworkCheck.Ok -> {
                            settings.setNetworkColour(network, colour)
                            networkNotes[network]!!.text =
                                if (check.adjusted) "Saved. It is lightened or darkened a little in one theme to stay readable." else "Saved."
                            refreshNetworks()
                        }
                    }
                }
            }
            button(row, "Reset", networkId(network, "reset"), description = "Use the generated $label colour") {
                settings.setNetworkColour(network, null)
                findViewById<EditText>(networkId(network, "hex")).setText("")
                networkNotes[network]!!.text = "Using the generated colour."
                refreshNetworks()
            }
            column.addView(row)
            networkNotes[network] = note(column, networkId(network, "note"))
        }
    }

    private fun networkId(network: String, part: String) = when ("$part:$network") {
        "hex:messenger" -> R.id.settings_net_hex_messenger
        "hex:telegram" -> R.id.settings_net_hex_telegram
        "hex:instagram" -> R.id.settings_net_hex_instagram
        "hex:whatsapp" -> R.id.settings_net_hex_whatsapp
        "set:messenger" -> R.id.settings_net_set_messenger
        "set:telegram" -> R.id.settings_net_set_telegram
        "set:instagram" -> R.id.settings_net_set_instagram
        "set:whatsapp" -> R.id.settings_net_set_whatsapp
        "reset:messenger" -> R.id.settings_net_reset_messenger
        "reset:telegram" -> R.id.settings_net_reset_telegram
        "reset:instagram" -> R.id.settings_net_reset_instagram
        "reset:whatsapp" -> R.id.settings_net_reset_whatsapp
        "note:messenger" -> R.id.settings_net_note_messenger
        "note:telegram" -> R.id.settings_net_note_telegram
        "note:instagram" -> R.id.settings_net_note_instagram
        else -> R.id.settings_net_note_whatsapp
    }

    /** The mark of each network is drawn in the colour it will have; its letter and name are there either way. */
    private fun refreshNetworks() {
        val p = palette
        for ((network, view) in networkMarks) {
            view.setTextColor(
                when (network) {
                    "messenger" -> p.networkMessenger
                    "telegram" -> p.networkTelegram
                    "instagram" -> p.networkInstagram
                    else -> p.networkWhatsapp
                },
            )
        }
        val enabled = settings.networkColours
        for (network in AppSettings.NETWORKS) {
            for (part in listOf("hex", "set", "reset")) findViewById<View>(networkId(network, part)).isEnabled = enabled
        }
    }

    // ---- bubbles ----------------------------------------------------------------------------------------------

    private fun buildBubbles(column: LinearLayout) {
        text(column, "Corner roundness of message bubbles.", R.style.TextAppearance_App_Secondary)
        val value = text(column, "")
        SeekBar(this).also {
            it.id = R.id.settings_radius
            it.max = AppSettings.MAX_RADIUS
            it.progress = settings.bubbleRadiusDp
            it.minimumHeight = px(R.dimen.touch_min)
            it.contentDescription = "Bubble corner radius"
            value.text = radiusText(it.progress)
            it.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    settings.bubbleRadiusDp = progress
                    value.text = radiusText(progress)
                    showBubble()
                    showAccent(settings.accent)
                }

                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
            column.addView(it)
        }
        bubblePreview = text(column, "An incoming message looks like this.").also { it.id = R.id.settings_bubble_preview }
        showBubble()
    }

    private fun radiusText(dp: Int) = if (dp == 0) "Square corners" else "$dp dp corners"

    private fun showBubble() {
        if (!::bubblePreview.isInitialized) return
        val p = palette
        bubble(bubblePreview, p.bubbleIn, p.onBubbleIn, settings.bubbleRadiusDp)
    }

    // ---- background -------------------------------------------------------------------------------------------

    private fun buildBackground(column: LinearLayout) {
        text(column, "Behind the messages in a chat. Pictures are copied into the app, so no storage permission is needed, and they are covered so the text stays readable.", R.style.TextAppearance_App_Secondary)
        val kinds = listOf("Plain", "Colour", "Picture")
        radios(column, kinds, settings.backgroundKind.ordinal) {
            settings.backgroundKind = BackgroundKind.entries[it]
            showBackground()
        }
        colourGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(colourGroup)
        pictureGroup = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(pictureGroup)
        button(pictureGroup, "Choose picture", R.id.settings_picture_choose) {
            startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), PICK_PICTURE)
        }
        button(pictureGroup, "Remove picture", R.id.settings_picture_remove) {
            BackgroundPicture.remove(this)
            settings.backgroundKind = BackgroundKind.NONE
            recreate()
        }
        coverNote = text(pictureGroup, "", R.style.TextAppearance_App_Secondary).also { it.id = R.id.settings_cover_note }
        dim = SeekBar(this).also {
            it.id = R.id.settings_dim
            it.max = 95
            it.progress = settings.dimPercent
            it.minimumHeight = px(R.dimen.touch_min)
            it.contentDescription = "How much the picture is covered"
            it.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    val least = Backgrounds.minimumCover(palette)
                    if (fromUser && progress < least) bar.progress = least
                    settings.dimPercent = bar.progress
                    showBackground()
                }

                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
            pictureGroup.addView(it)
        }
        backgroundNote = text(column, "", R.style.TextAppearance_App_Secondary).also { it.id = R.id.settings_bg_note }
        backgroundPreview = FrameLayout(this).apply { id = R.id.settings_bg_preview }
        previewPicture = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        previewScrim = View(this).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        previewText = TextView(this).apply {
            text = "Sample text on this background"
            setTextAppearance(R.style.TextAppearance_App_Body)
            gravity = Gravity.CENTER
        }
        backgroundPreview.addView(previewPicture, FrameLayout.LayoutParams(-1, -1))
        backgroundPreview.addView(previewScrim, FrameLayout.LayoutParams(-1, -1))
        backgroundPreview.addView(previewText, FrameLayout.LayoutParams(-1, -1))
        column.addView(backgroundPreview, LinearLayout.LayoutParams(-1, px(R.dimen.preview_height)))
    }

    private var previewAsk = 0

    private fun showBackground() {
        if (!::colourGroup.isInitialized) return
        val p = palette
        val kind = settings.backgroundKind
        colourGroup.visibility = if (kind == BackgroundKind.COLOUR) View.VISIBLE else View.GONE
        pictureGroup.visibility = if (kind == BackgroundKind.PICTURE) View.VISIBLE else View.GONE
        colourGroup.removeAllViews()
        val offered = Backgrounds.offered(dark, p)
        if (kind == BackgroundKind.COLOUR) {
            val shownIndex = if (offered.any { it.first == settings.backgroundColour }) settings.backgroundColour else offered.firstOrNull()?.first
            val labels = offered.map { Backgrounds.CHOICES[it.first].name }
            if (offered.isEmpty()) {
                text(colourGroup, "No plain colour keeps the text readable with this accent.", R.style.TextAppearance_App_Secondary)
            } else {
                radios(colourGroup, labels, offered.indexOfFirst { it.first == shownIndex }) {
                    settings.backgroundColour = offered[it].first
                    showBackground()
                }
            }
        }
        val solid = Backgrounds.solid(this)
        val least = Backgrounds.minimumCover(p)
        val cover = Backgrounds.cover(settings.dimPercent, p, solid)
        if (dim.progress < least && kind == BackgroundKind.PICTURE) dim.progress = least
        coverNote.text = "Cover: ${if (solid) 100 else maxOf(dim.progress, least)} percent (at least $least so that the text stays readable)."
        backgroundNote.text = if (solid && kind == BackgroundKind.PICTURE) {
            "The system's high contrast text is on, so the picture is not shown and the plain colour is used."
        } else if (kind == BackgroundKind.PICTURE && !BackgroundPicture.exists(this)) {
            "No picture chosen yet."
        } else {
            ""
        }
        val pictureShown = kind == BackgroundKind.PICTURE && !solid && BackgroundPicture.exists(this)
        previewAsk++
        if (!pictureShown) {
            previewPicture.setImageBitmap(null)
        } else {
            val asked = previewAsk
            val now = BackgroundPicture.cached(this)
            if (now != null) previewPicture.setImageBitmap(now) else BackgroundPicture.loadAsync(this) { if (!isDestroyed && asked == previewAsk) previewPicture.setImageBitmap(it) }
        }
        val base = when {
            kind == BackgroundKind.COLOUR -> offered.firstOrNull { it.first == settings.backgroundColour }?.second ?: p.surface
            else -> p.surface
        }
        val scrim = if (pictureShown) Color.argb(cover * 255 / 100, Color.red(p.surface), Color.green(p.surface), Color.blue(p.surface)) else Color.TRANSPARENT
        backgroundPreview.setBackgroundColor(base)
        previewScrim.setBackgroundColor(scrim)
        previewText.setTextColor(p.onSurface)
        backgroundPreview.contentDescription = "Preview of the chat background"
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (requestCode != PICK_PICTURE || resultCode != RESULT_OK || uri == null) return
        thread {
            val saved = BackgroundPicture.save(this, uri)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (saved) {
                    settings.backgroundKind = BackgroundKind.PICTURE
                    showBackground()
                } else {
                    backgroundNote.text = "That picture could not be read."
                }
            }
        }
    }
}
