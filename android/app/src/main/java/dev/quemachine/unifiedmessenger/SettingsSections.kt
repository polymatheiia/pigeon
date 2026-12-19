package dev.quemachine.unifiedmessenger

import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView

/** The theme: light, dark or the system's. Choosing it starts the screen again in it. */
internal class ThemeSection(private val kit: SettingsKit, private val settings: AppSettings, private val restart: () -> Unit) : SettingsSection {
    override fun build(column: LinearLayout) {
        kit.heading(column, "Theme")
        kit.radios(column, ThemeChoice.entries.map { it.label }, settings.theme.ordinal) {
            settings.theme = ThemeChoice.entries[it]
            restart()
        }.id = R.id.settings_theme
    }
}

/** The text size, as a share of the system's. It is applied as the screen starts, so choosing it starts the screen again. */
internal class TextSizeSection(private val kit: SettingsKit, private val settings: AppSettings, private val restart: () -> Unit) : SettingsSection {
    override fun build(column: LinearLayout) {
        kit.heading(column, "Text size")
        kit.text(column, "Follows the system text size, scaled by this.", R.style.TextAppearance_App_Secondary)
        kit.radios(column, AppSettings.TEXT_PERCENTS.map { "$it percent" }, AppSettings.TEXT_PERCENTS.indexOf(settings.textPercent)) {
            settings.textPercent = AppSettings.TEXT_PERCENTS[it]
            restart()
        }
    }
}

/** The corner roundness of the message bubbles, with a sample of an incoming one. [onRadius] repaints what else shows the corners. */
internal class BubbleSection(private val kit: SettingsKit, private val settings: AppSettings, private val onRadius: () -> Unit) : SettingsSection {
    private lateinit var preview: TextView

    override fun build(column: LinearLayout) {
        kit.heading(column, "Message bubbles")
        kit.text(column, "Corner roundness of message bubbles.", R.style.TextAppearance_App_Secondary)
        val value = kit.text(column, "")
        SeekBar(kit.screen).also {
            it.id = R.id.settings_radius
            it.max = AppSettings.MAX_RADIUS
            it.progress = settings.bubbleRadiusDp
            it.minimumHeight = kit.px(R.dimen.touch_min)
            it.contentDescription = "Bubble corner radius"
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
        preview = kit.text(column, "An incoming message looks like this.").also { it.id = R.id.settings_bubble_preview }
        refresh()
    }

    private fun radiusText(dp: Int) = if (dp == 0) "Square corners" else "$dp dp corners"

    override fun refresh() {
        if (!::preview.isInitialized) return
        val p = kit.palette
        kit.bubble(preview, p.bubbleIn, p.onBubbleIn, settings.bubbleRadiusDp)
    }
}

/** How close the rows of the chat list are. */
internal class DensitySection(private val kit: SettingsKit, private val settings: AppSettings) : SettingsSection {
    override fun build(column: LinearLayout) {
        kit.heading(column, "List density")
        kit.radios(column, Density.entries.map { it.label }, settings.density.ordinal) { settings.density = Density.entries[it] }
    }
}

/** Whether a notification shows the sender and the text while the phone is locked. */
internal class LockScreenSection(private val kit: SettingsKit, private val settings: AppSettings) : SettingsSection {
    override fun build(column: LinearLayout) {
        kit.heading(column, "Notifications")
        kit.text(column, "Off: while the phone is locked, a notification says only that a message came. On: it shows the sender and the text.", R.style.TextAppearance_App_Secondary)
        kit.switch(column, R.id.settings_lock_text, "Show message text on the lock screen", settings.lockScreenText) { settings.lockScreenText = it }
    }
}

/** The launcher icon. */
internal class IconSection(private val kit: SettingsKit, private val settings: AppSettings) : SettingsSection {
    override fun build(column: LinearLayout) {
        kit.heading(column, "App icon")
        kit.text(column, "Changes the launcher icon. Some launchers take a moment to show it.", R.style.TextAppearance_App_Secondary)
        kit.radios(column, AppIcon.entries.map { it.label }, settings.icon.ordinal) {
            settings.icon = AppIcon.entries[it]
            AppIcons.apply(kit.screen, settings.icon)
        }
    }
}
