package dev.polymatheiia.pigeon

import android.graphics.drawable.GradientDrawable
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The accent colour: presets, a typed colour, and a preview of an outgoing message. A colour that cannot be read in
 * both themes is refused and not saved; a saved one is told to [onSaved], so the rest of the screen can take it.
 */
internal class AccentSection(
    private val kit: SettingsKit,
    private val settings: AppSettings,
    private val onSaved: () -> Unit,
) : SettingsSection {
    private lateinit var hex: EditText
    private lateinit var note: TextView
    private lateinit var preview: TextView

    override fun build(column: LinearLayout) {
        kit.heading(column, kit.string(R.string.settings_accent_colour))
        kit.text(column, kit.string(R.string.settings_one_colour_drives_the_rest), R.style.TextAppearance_App_Secondary)
        val presets = LinearLayout(kit.screen).apply { orientation = LinearLayout.HORIZONTAL }
        val scroll = HorizontalScrollView(kit.screen).apply {
            isHorizontalScrollBarEnabled = false
            // The preset that is cut by the edge says there are more.
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(kit.px(R.dimen.space_xl))
            addView(presets)
        }
        for ((name, colour) in ACCENT_PRESETS) {
            kit.button(presets, name, description = kit.string(R.string.settings_use_as_the_accent_colour, name)) { tryAccent(colour) }.apply {
                setCompoundDrawablesRelative(sample(colour), null, null, null)
                compoundDrawablePadding = kit.px(R.dimen.space_s)
            }
        }
        column.addView(scroll)
        hex = kit.field(column, R.id.settings_accent_hex, kit.string(R.string.settings_accent_colour_as_hex_like), colourText(settings.accent))
        val row = LinearLayout(kit.screen).apply { orientation = LinearLayout.HORIZONTAL }
        kit.button(row, kit.string(R.string.settings_use_this_colour), R.id.settings_accent_apply, kind = Look.Kind.FILLED) {
            val colour = parseColour(hex.text.toString())
            if (colour == null) note.text = kit.string(R.string.settings_type_six_hex_digits_like) else tryAccent(colour)
        }
        kit.button(row, kit.string(R.string.settings_reset), R.id.settings_accent_reset) { tryAccent(PaletteGenerator.DEFAULT_ACCENT) }
        column.addView(row)
        note = kit.note(column, R.id.settings_accent_note)
        preview = kit.text(column, "").also { it.id = R.id.settings_accent_preview }
    }

    /** A dot of [colour] itself, with an outline so that it shows on a button of nearly the same colour. */
    private fun sample(colour: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(colour)
        setStroke(kit.px(R.dimen.outline_width), kit.screen.look.palette.outline)
        val size = Ui.dp(kit.screen, 16)
        setBounds(0, 0, size, size)
    }

    private fun tryAccent(colour: Int) {
        when (val check = LookChoices.checkAccent(colour)) {
            // Nothing is saved, and the preview keeps showing what is in use.
            is AccentCheck.Refused -> note.text = kit.string(R.string.settings_not_used, check.reason)
            is AccentCheck.Ok -> {
                settings.accent = colour
                hex.setText(colourText(colour))
                note.text = if (check.adjusted) kit.string(R.string.settings_saved_it_is_lightened_or) else kit.string(R.string.settings_saved)
                onSaved()
            }
        }
    }

    /** The preview of an outgoing message, as the saved accent and the saved corners draw it. */
    override fun refresh() {
        val check = LookChoices.checkAccent(settings.accent) as? AccentCheck.Ok ?: return
        val dark = kit.dark
        val shown = if (dark) check.dark else check.light
        preview.text = kit.string(if (dark) R.string.settings_preview_dark else R.string.settings_preview_light)
        kit.bubble(preview, shown.bubbleOut, shown.onBubbleOut, settings.bubbleRadiusDp)
        preview.contentDescription = preview.text
    }
}
