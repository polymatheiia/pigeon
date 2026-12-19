package dev.quemachine.unifiedmessenger

import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** Whether each network has its own colour, and which: each is checked against the accent and refused if it cannot be read. */
internal class NetworkColoursSection(
    private val kit: SettingsKit,
    private val settings: AppSettings,
) : SettingsSection {
    private class Row(val mark: TextView, val hex: EditText, val note: TextView, val buttons: MutableList<android.view.View> = mutableListOf())

    private val rows = linkedMapOf<String, Row>()

    override fun build(column: LinearLayout) {
        kit.heading(column, "Network colours")
        kit.text(column, "Off: every network uses the accent and is told apart by its letter and name. On: each network can have its own colour.", R.style.TextAppearance_App_Secondary)
        kit.switch(column, R.id.settings_network_colours, "Use a colour for each network", settings.networkColours) { on ->
            settings.networkColours = on
            refresh()
        }
        for (network in AppSettings.NETWORKS) {
            val label = networkLabel(network)
            val mark = kit.text(column, "${LookChoices.MARKS[network]}  $label", R.style.TextAppearance_App_Heading)
            val hex = kit.field(
                column, networkId(network, "hex"), "$label colour as hex, like #1D668B",
                settings.networkColour(network)?.let(::colourText) ?: "",
            )
            val buttons = LinearLayout(kit.screen).apply { orientation = LinearLayout.HORIZONTAL }
            // The note is made after the buttons; the buttons say what it says through the row.
            lateinit var row: Row
            val set = kit.button(buttons, "Set", networkId(network, "set"), description = "Set the $label colour") { set(network, row) }
            val reset = kit.button(buttons, "Reset", networkId(network, "reset"), description = "Use the generated $label colour") {
                settings.setNetworkColour(network, null)
                row.hex.setText("")
                row.note.text = "Using the generated colour."
                refresh()
            }
            column.addView(buttons)
            val note = kit.note(column, networkId(network, "note"))
            row = Row(mark, hex, note, mutableListOf(hex, set, reset))
            rows[network] = row
        }
    }

    private fun set(network: String, row: Row) {
        val colour = parseColour(row.hex.text.toString())
        if (colour == null) {
            row.note.text = "Type six hex digits, like #1D668B."
            return
        }
        when (val check = LookChoices.checkNetwork(network, colour, settings.accent)) {
            is NetworkCheck.Refused -> row.note.text = "Not used. ${check.reason}"
            is NetworkCheck.Ok -> {
                settings.setNetworkColour(network, colour)
                row.note.text = if (check.adjusted) "Saved. It is lightened or darkened a little in one theme to stay readable." else "Saved."
                refresh()
            }
        }
    }

    /** The mark of each network is drawn in the colour it will have; its letter and name are there either way. */
    override fun refresh() {
        val p = kit.palette
        val enabled = settings.networkColours
        for ((network, row) in rows) {
            row.mark.setTextColor(
                when (network) {
                    "messenger" -> p.networkMessenger
                    "telegram" -> p.networkTelegram
                    "instagram" -> p.networkInstagram
                    else -> p.networkWhatsapp
                },
            )
            row.buttons.forEach { it.isEnabled = enabled }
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
}
