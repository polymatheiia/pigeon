package dev.quemachine.unifiedmessenger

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
        kit.heading(column, "Accent colour")
        kit.text(column, "One colour drives the rest. It is checked in the light and the dark theme; a colour that cannot be read in both is not used.", R.style.TextAppearance_App_Secondary)
        val presets = LinearLayout(kit.screen).apply { orientation = LinearLayout.HORIZONTAL }
        val scroll = HorizontalScrollView(kit.screen).apply {
            isHorizontalScrollBarEnabled = false
            // The preset that is cut by the edge says there are more.
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(kit.px(R.dimen.space_xl))
            addView(presets)
        }
        for ((name, colour) in ACCENT_PRESETS) {
            kit.button(presets, name, description = "Use $name as the accent colour") { tryAccent(colour) }
        }
        column.addView(scroll)
        hex = kit.field(column, R.id.settings_accent_hex, "Accent colour as hex, like #2F5DA8", colourText(settings.accent))
        val row = LinearLayout(kit.screen).apply { orientation = LinearLayout.HORIZONTAL }
        kit.button(row, "Use this colour", R.id.settings_accent_apply) {
            val colour = parseColour(hex.text.toString())
            if (colour == null) note.text = "Type six hex digits, like #2F5DA8." else tryAccent(colour)
        }
        kit.button(row, "Reset", R.id.settings_accent_reset) { tryAccent(PaletteGenerator.DEFAULT_ACCENT) }
        column.addView(row)
        note = kit.note(column, R.id.settings_accent_note)
        preview = kit.text(column, "").also { it.id = R.id.settings_accent_preview }
    }

    private fun tryAccent(colour: Int) {
        when (val check = LookChoices.checkAccent(colour)) {
            // Nothing is saved, and the preview keeps showing what is in use.
            is AccentCheck.Refused -> note.text = "Not used. ${check.reason}"
            is AccentCheck.Ok -> {
                settings.accent = colour
                hex.setText(colourText(colour))
                note.text = if (check.adjusted) "Saved. It is lightened or darkened a little in one theme to stay readable." else "Saved."
                onSaved()
            }
        }
    }

    /** The preview of an outgoing message, as the saved accent and the saved corners draw it. */
    override fun refresh() {
        val check = LookChoices.checkAccent(settings.accent) as? AccentCheck.Ok ?: return
        val dark = kit.dark
        val shown = if (dark) check.dark else check.light
        preview.text = "Preview in the ${if (dark) "dark" else "light"} theme: this is how an outgoing message looks."
        kit.bubble(preview, shown.bubbleOut, shown.onBubbleOut, settings.bubbleRadiusDp)
        preview.contentDescription = preview.text
    }
}
