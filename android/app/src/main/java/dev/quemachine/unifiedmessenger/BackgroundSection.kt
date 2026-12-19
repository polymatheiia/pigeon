package dev.quemachine.unifiedmessenger

import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.concurrent.thread

/**
 * What is behind the messages of a chat: plain, a colour that keeps the text readable, or the owner's picture under
 * a cover, with a preview of the choice. The picture is picked through [pick] and handed back to [onPicked].
 */
internal class BackgroundSection(
    private val kit: SettingsKit,
    private val settings: AppSettings,
    /** Starts the picker for a picture; the result comes back to [onPicked]. */
    private val pick: (Intent) -> Unit,
    /** The picture was removed: the screen starts over, as it is without one. */
    private val removed: () -> Unit,
) : SettingsSection {
    private lateinit var preview: FrameLayout
    private lateinit var previewPicture: ImageView
    private lateinit var previewScrim: View
    private lateinit var previewText: TextView
    private lateinit var colourGroup: LinearLayout
    private lateinit var pictureGroup: LinearLayout
    private lateinit var coverNote: TextView
    private lateinit var note: TextView
    private lateinit var dim: SeekBar
    private var previewAsk = 0

    override fun build(column: LinearLayout) {
        val screen = kit.screen
        kit.heading(column, "Chat background")
        kit.text(column, "Behind the messages in a chat. Pictures are copied into the app, so no storage permission is needed, and they are covered so the text stays readable.", R.style.TextAppearance_App_Secondary)
        val kinds = listOf("Plain", "Colour", "Picture")
        kit.radios(column, kinds, settings.backgroundKind.ordinal) {
            settings.backgroundKind = BackgroundKind.entries[it]
            refresh()
        }
        colourGroup = LinearLayout(screen).apply { orientation = LinearLayout.VERTICAL }
        column.addView(colourGroup)
        pictureGroup = LinearLayout(screen).apply { orientation = LinearLayout.VERTICAL }
        column.addView(pictureGroup)
        kit.button(pictureGroup, "Choose picture", R.id.settings_picture_choose) {
            pick(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE))
        }
        kit.button(pictureGroup, "Remove picture", R.id.settings_picture_remove) {
            BackgroundPicture.remove(screen)
            settings.backgroundKind = BackgroundKind.NONE
            removed()
        }
        coverNote = kit.text(pictureGroup, "", R.style.TextAppearance_App_Secondary).also { it.id = R.id.settings_cover_note }
        dim = SeekBar(screen).also {
            it.id = R.id.settings_dim
            it.max = 95
            it.progress = settings.dimPercent
            it.minimumHeight = kit.px(R.dimen.touch_min)
            it.contentDescription = "How much the picture is covered"
            it.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    val least = Backgrounds.minimumCover(kit.palette)
                    if (fromUser && progress < least) bar.progress = least
                    settings.dimPercent = bar.progress
                    refresh()
                }

                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
            pictureGroup.addView(it)
        }
        note = kit.text(column, "", R.style.TextAppearance_App_Secondary).also { it.id = R.id.settings_bg_note }
        preview = FrameLayout(screen).apply { id = R.id.settings_bg_preview }
        previewPicture = ImageView(screen).apply { scaleType = ImageView.ScaleType.CENTER_CROP; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        previewScrim = View(screen).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        previewText = TextView(screen).apply {
            text = "Sample text on this background"
            setTextAppearance(R.style.TextAppearance_App_Body)
            gravity = Gravity.CENTER
        }
        preview.addView(previewPicture, FrameLayout.LayoutParams(-1, -1))
        preview.addView(previewScrim, FrameLayout.LayoutParams(-1, -1))
        preview.addView(previewText, FrameLayout.LayoutParams(-1, -1))
        column.addView(preview, LinearLayout.LayoutParams(-1, kit.px(R.dimen.preview_height)))
    }

    override fun refresh() {
        val screen = kit.screen
        val p = kit.palette
        val kind = settings.backgroundKind
        colourGroup.visibility = if (kind == BackgroundKind.COLOUR) View.VISIBLE else View.GONE
        pictureGroup.visibility = if (kind == BackgroundKind.PICTURE) View.VISIBLE else View.GONE
        colourGroup.removeAllViews()
        val offered = Backgrounds.offered(kit.dark, p)
        if (kind == BackgroundKind.COLOUR) {
            val shownIndex = if (offered.any { it.first == settings.backgroundColour }) settings.backgroundColour else offered.firstOrNull()?.first
            val labels = offered.map { Backgrounds.CHOICES[it.first].name }
            if (offered.isEmpty()) {
                kit.text(colourGroup, "No plain colour keeps the text readable with this accent.", R.style.TextAppearance_App_Secondary)
            } else {
                kit.radios(colourGroup, labels, offered.indexOfFirst { it.first == shownIndex }) {
                    settings.backgroundColour = offered[it].first
                    refresh()
                }
            }
        }
        val solid = Backgrounds.solid(screen)
        val least = Backgrounds.minimumCover(p)
        val cover = Backgrounds.cover(settings.dimPercent, p, solid)
        if (dim.progress < least && kind == BackgroundKind.PICTURE) dim.progress = least
        coverNote.text = "Cover: ${if (solid) 100 else maxOf(dim.progress, least)} percent (at least $least so that the text stays readable)."
        note.text = if (solid && kind == BackgroundKind.PICTURE) {
            "The system's high contrast text is on, so the picture is not shown and the plain colour is used."
        } else if (kind == BackgroundKind.PICTURE && !BackgroundPicture.exists(screen)) {
            "No picture chosen yet."
        } else {
            ""
        }
        val pictureShown = kind == BackgroundKind.PICTURE && !solid && BackgroundPicture.exists(screen)
        previewAsk++
        if (!pictureShown) {
            previewPicture.setImageBitmap(null)
        } else {
            val asked = previewAsk
            val now = BackgroundPicture.cached(screen)
            if (now != null) previewPicture.setImageBitmap(now) else BackgroundPicture.loadAsync(screen) { if (!screen.isDestroyed && asked == previewAsk) previewPicture.setImageBitmap(it) }
        }
        val base = when {
            kind == BackgroundKind.COLOUR -> offered.firstOrNull { it.first == settings.backgroundColour }?.second ?: p.surface
            else -> p.surface
        }
        val scrim = if (pictureShown) Color.argb(cover * 255 / 100, Color.red(p.surface), Color.green(p.surface), Color.blue(p.surface)) else Color.TRANSPARENT
        preview.setBackgroundColor(base)
        previewScrim.setBackgroundColor(scrim)
        previewText.setTextColor(p.onSurface)
        preview.contentDescription = "Preview of the chat background"
    }

    /** The owner picked a picture: it is copied into the app off the main thread, then chosen. */
    fun picked(uri: Uri?) {
        if (uri == null) return
        thread {
            val saved = BackgroundPicture.save(kit.screen, uri)
            kit.screen.runOnUiThread {
                if (kit.screen.isDestroyed) return@runOnUiThread
                if (saved) {
                    settings.backgroundKind = BackgroundKind.PICTURE
                    refresh()
                } else {
                    note.text = "That picture could not be read."
                }
            }
        }
    }
}
