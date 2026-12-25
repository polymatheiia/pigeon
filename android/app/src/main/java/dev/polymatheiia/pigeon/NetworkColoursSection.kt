package dev.polymatheiia.pigeon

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
        kit.heading(column, kit.string(R.string.settings_network_colours))
        kit.text(column, kit.string(R.string.settings_off_every_network_uses_the), R.style.TextAppearance_App_Secondary)
        kit.switch(column, R.id.settings_network_colours, kit.string(R.string.settings_use_a_colour_for_each), settings.networkColours) { on ->
            settings.networkColours = on
            refresh()
        }
        for (network in AppSettings.NETWORKS) {
            val kind = NetworkKind.entries.first { it.id == network }
            if (!kind.available) continue
            val label = kind.label
            val mark = kit.text(column, "${LookChoices.MARKS[network]}  $label", R.style.TextAppearance_App_Heading)
            val hex = kit.field(
                column, networkId(network, "hex"), kit.string(R.string.settings_colour_as_hex_like_1d668b, label),
                settings.networkColour(network)?.let(::colourText) ?: "",
            )
            val buttons = LinearLayout(kit.screen).apply { orientation = LinearLayout.HORIZONTAL }
            // The note is made after the buttons; the buttons say what it says through the row.
            lateinit var row: Row
            val set = kit.button(buttons, kit.string(R.string.settings_set), networkId(network, "set"), description = kit.string(R.string.settings_set_the_colour, label)) { set(network, row) }
            val reset = kit.button(buttons, kit.string(R.string.settings_reset), networkId(network, "reset"), description = kit.string(R.string.settings_use_the_generated_colour, label)) {
                settings.setNetworkColour(network, null)
                row.hex.setText("")
                row.note.text = kit.string(R.string.settings_using_the_generated_colour)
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
            row.note.text = kit.string(R.string.settings_type_six_hex_digits_like2)
            return
        }
        when (val check = LookChoices.checkNetwork(network, colour, settings.accent)) {
            is NetworkCheck.Refused -> row.note.text = kit.string(R.string.settings_not_used, check.reason)
            is NetworkCheck.Ok -> {
                settings.setNetworkColour(network, colour)
                row.note.text = if (check.adjusted) kit.string(R.string.settings_saved_it_is_lightened_or) else kit.string(R.string.settings_saved)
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
                    "matrix" -> p.networkMatrix
                    "signal" -> p.networkSignal
                    "simplex" -> p.networkSimplex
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
        "hex:signal" -> R.id.settings_net_hex_signal
        "hex:simplex" -> R.id.settings_net_hex_simplex
        "hex:whatsapp" -> R.id.settings_net_hex_whatsapp
        "hex:matrix" -> R.id.settings_net_hex_matrix
        "set:messenger" -> R.id.settings_net_set_messenger
        "set:telegram" -> R.id.settings_net_set_telegram
        "set:instagram" -> R.id.settings_net_set_instagram
        "set:signal" -> R.id.settings_net_set_signal
        "set:simplex" -> R.id.settings_net_set_simplex
        "set:whatsapp" -> R.id.settings_net_set_whatsapp
        "set:matrix" -> R.id.settings_net_set_matrix
        "reset:messenger" -> R.id.settings_net_reset_messenger
        "reset:telegram" -> R.id.settings_net_reset_telegram
        "reset:instagram" -> R.id.settings_net_reset_instagram
        "reset:signal" -> R.id.settings_net_reset_signal
        "reset:simplex" -> R.id.settings_net_reset_simplex
        "reset:whatsapp" -> R.id.settings_net_reset_whatsapp
        "reset:matrix" -> R.id.settings_net_reset_matrix
        "note:messenger" -> R.id.settings_net_note_messenger
        "note:telegram" -> R.id.settings_net_note_telegram
        "note:instagram" -> R.id.settings_net_note_instagram
        "note:matrix" -> R.id.settings_net_note_matrix
        "note:signal" -> R.id.settings_net_note_signal
        "note:simplex" -> R.id.settings_net_note_simplex
        else -> R.id.settings_net_note_whatsapp
    }
}
