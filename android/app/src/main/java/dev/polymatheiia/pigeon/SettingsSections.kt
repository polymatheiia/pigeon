package dev.polymatheiia.pigeon

import android.app.role.RoleManager
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/** The theme: light, dark or the system's. Choosing it starts the screen again in it. */
internal class ThemeSection(private val kit: SettingsKit, private val settings: AppSettings, private val restart: () -> Unit) : SettingsSection {
    override fun build(column: LinearLayout) {
        kit.heading(column, kit.string(R.string.settings_theme))
        kit.radios(column, ThemeChoice.entries.map { it.label }, settings.theme.ordinal) {
            settings.theme = ThemeChoice.entries[it]
            restart()
        }.id = R.id.settings_theme
    }
}

/** The text size, as a share of the system's. It is applied as the screen starts, so choosing it starts the screen again. */
internal class TextSizeSection(private val kit: SettingsKit, private val settings: AppSettings, private val restart: () -> Unit) : SettingsSection {
    override fun build(column: LinearLayout) {
        kit.heading(column, kit.string(R.string.settings_text_size))
        kit.text(column, kit.string(R.string.settings_follows_the_system_text_size), R.style.TextAppearance_App_Secondary)
        kit.radios(column, AppSettings.TEXT_PERCENTS.map { kit.string(R.string.settings_percent, it) }, AppSettings.TEXT_PERCENTS.indexOf(settings.textPercent)) {
            settings.textPercent = AppSettings.TEXT_PERCENTS[it]
            restart()
        }
    }
}

/** The corner roundness of the message bubbles, with a sample of an incoming one. [onRadius] repaints what else shows the corners. */
internal class BubbleSection(private val kit: SettingsKit, private val settings: AppSettings, private val onRadius: () -> Unit) : SettingsSection {
    private lateinit var preview: TextView

    override fun build(column: LinearLayout) {
        kit.heading(column, kit.string(R.string.settings_message_bubbles))
        kit.text(column, kit.string(R.string.settings_corner_roundness_of_message_bubbles), R.style.TextAppearance_App_Secondary)
        val value = kit.text(column, "")
        SeekBar(kit.screen).also {
            it.id = R.id.settings_radius
            it.max = AppSettings.MAX_RADIUS
            it.progress = settings.bubbleRadiusDp
            it.minimumHeight = kit.px(R.dimen.touch_min)
            it.contentDescription = kit.string(R.string.settings_bubble_corner_radius)
            value.text = radiusText(it.progress)
            it.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    settings.bubbleRadiusDp = progress
                    value.text = radiusText(progress)
                    onRadius()
                }

                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
            column.addView(it)
        }
        preview = kit.text(column, kit.string(R.string.settings_an_incoming_message_looks_like)).also { it.id = R.id.settings_bubble_preview }
        refresh()
    }

    private fun radiusText(dp: Int) = if (dp == 0) kit.string(R.string.settings_square_corners) else kit.string(R.string.settings_dp_corners, dp)

    override fun refresh() {
        if (!::preview.isInitialized) return
        val p = kit.palette
        kit.bubble(preview, p.bubbleIn, p.onBubbleIn, settings.bubbleRadiusDp)
    }
}

/** How close the rows of the chat list are. */
internal class DensitySection(private val kit: SettingsKit, private val settings: AppSettings) : SettingsSection {
    override fun build(column: LinearLayout) {
        kit.heading(column, kit.string(R.string.settings_list_density))
        kit.radios(column, Density.entries.map { it.label }, settings.density.ordinal) { settings.density = Density.entries[it] }
    }
}

/** Whether a notification shows the sender and the text while the phone is locked. */
internal class LockScreenSection(private val kit: SettingsKit, private val settings: AppSettings) : SettingsSection {
    override fun build(column: LinearLayout) {
        kit.heading(column, kit.string(R.string.settings_notifications))
        kit.text(column, kit.string(R.string.settings_off_while_the_phone_is), R.style.TextAppearance_App_Secondary)
        kit.switch(column, R.id.settings_lock_text, kit.string(R.string.settings_show_message_text_on_the), settings.lockScreenText) { settings.lockScreenText = it }
            .isEnabled = settings.lockedNotificationText
    }
}

/**
 * Making Pigeon the phone's SMS app. A button and not a switch: an app can ask for the role and cannot give it up,
 * which the owner does in Android's settings. Nothing in a build that cannot hold the role.
 */
internal class SmsSection(private val kit: SettingsKit, private val press: () -> Unit) : SettingsSection {
    private var box: LinearLayout? = null

    /** Android answered a request without giving the role, which it may do without asking the owner. */
    var refused = false

    override fun build(column: LinearLayout) {
        val screen = kit.screen
        if (!SmsRole.offered(screen) || !screen.getSystemService(RoleManager::class.java).isRoleAvailable(RoleManager.ROLE_SMS)) return
        box = LinearLayout(screen).also {
            it.orientation = LinearLayout.VERTICAL
            column.addView(it)
        }
        refresh()
    }

    override fun refresh() {
        val box = box ?: return
        val held = SmsRole.held(kit.screen)
        box.removeAllViews()
        kit.heading(box, kit.string(R.string.settings_sms))
        val about = when {
            held -> R.string.settings_sms_held
            refused -> R.string.settings_sms_refused
            else -> R.string.settings_sms_about
        }
        kit.text(box, kit.string(about), R.style.TextAppearance_App_Secondary)
        val label = if (held || refused) R.string.settings_sms_change else R.string.settings_sms_use
        kit.button(box, kit.string(label), R.id.settings_sms, onClick = press)
    }
}

/** What a Matrix account tells others, and whom it gives the keys of its messages. */
internal class MatrixSection(private val kit: SettingsKit, private val settings: AppSettings) : SettingsSection {
    override fun build(column: LinearLayout) {
        kit.heading(column, kit.string(R.string.settings_matrix))
        kit.switch(column, R.id.settings_matrix_receipts, kit.string(R.string.settings_matrix_receipts), settings.matrixReadReceipts) {
            settings.matrixReadReceipts = it
        }
        kit.switch(column, R.id.settings_matrix_typing, kit.string(R.string.settings_matrix_typing), settings.matrixTyping) {
            settings.matrixTyping = it
        }
        kit.text(column, kit.string(R.string.settings_matrix_only_verified_about), R.style.TextAppearance_App_Secondary)
        kit.switch(column, R.id.settings_matrix_only_verified, kit.string(R.string.settings_matrix_only_verified), settings.matrixOnlyVerified) {
            settings.matrixOnlyVerified = it
            // The clients take it only as they are built. Closing one waits for the SDK.
            Engine.call(kit.screen, { api -> Engine.inbox(api).sources.filterIsInstance<MatrixSource>().forEach { source -> source.restart() } }) {}
        }
    }
}
