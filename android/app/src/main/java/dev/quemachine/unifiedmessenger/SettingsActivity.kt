package dev.quemachine.unifiedmessenger

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.ScrollView

private const val PICK_PICTURE = 72

/**
 * How the app looks: theme, accent, network colours, text size, bubble corners, list density, chat background and
 * launcher icon. Each choice is saved at once. A colour that would not stay readable is not saved, and the screen
 * says why. The screen is a column of sections, each its own class on [SettingsKit]; what one changes that another
 * shows (the accent reaches the buttons, the network marks, the bubbles and the background preview) is wired here.
 */
class SettingsActivity : ThemedActivity() {
    private lateinit var background: BackgroundSection

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val settings = AppSettings(this)
        val kit = SettingsKit(this)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = kit.px(R.dimen.space_l)
            setPadding(pad, pad, pad, pad)
        }
        kit.text(column, "Settings", R.style.TextAppearance_App_Title).isAccessibilityHeading = true

        lateinit var accent: AccentSection
        lateinit var bubbles: BubbleSection
        lateinit var networks: NetworkColoursSection
        accent = AccentSection(kit, settings) {
            accent.refresh()
            bubbles.refresh()
            // The buttons on this screen take the new accent at once.
            look.refresh()
            networks.refresh()
            background.refresh()
        }
        bubbles = BubbleSection(kit, settings) { bubbles.refresh(); accent.refresh() }
        networks = NetworkColoursSection(kit, settings)
        background = BackgroundSection(kit, settings, { startActivityForResult(it, PICK_PICTURE) }, ::recreate)
        val sections = listOf(
            ThemeSection(kit, settings, ::recreate), accent, networks, TextSizeSection(kit, settings, ::recreate), bubbles,
            DensitySection(kit, settings), background, LockScreenSection(kit, settings), IconSection(kit, settings),
        )
        sections.forEach { it.build(column) }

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
        accent.refresh()
        background.refresh()
        networks.refresh()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK_PICTURE && resultCode == RESULT_OK) background.picked(data?.data)
    }
}
