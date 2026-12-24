package dev.polymatheiia.pigeon

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout

/** The top of Settings: the way to the accounts, the permission to run in the background, and the screens about chats and data. */
internal class TopSection(private val kit: SettingsKit) : SettingsSection {
    private lateinit var accounts: Button
    private lateinit var background: Button
    private val screen get() = kit.screen

    override fun build(column: LinearLayout) {
        column.addView(kit.errorBanner())
        accounts = kit.button(column, kit.string(R.string.accounts_open), R.id.accounts_open) { open(Intent(screen, AccountsActivity::class.java)) }
        background = kit.button(column, kit.string(R.string.allow_background), R.id.allow_background) {
            open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${screen.packageName}")))
        }
        background.visibility = View.GONE
        (background.layoutParams as LinearLayout.LayoutParams).topMargin = kit.px(R.dimen.space_s)
        kit.heading(column, kit.string(R.string.settings_chats_and_data))
        val links = FlowRow(screen)
        kit.button(links, kit.string(R.string.suggestions), R.id.suggestions) { open(Intent(screen, SuggestionsActivity::class.java)) }
        kit.button(links, kit.string(R.string.folders_open), R.id.folders_open) { open(FolderEditorActivity.intent(screen)) }
        kit.button(links, kit.string(R.string.backup_open), R.id.backup_open) { open(Intent(screen, BackupActivity::class.java)) }
        kit.button(links, kit.string(R.string.show_log), R.id.show_log) { open(Intent(screen, LogActivity::class.java)) }
        column.addView(links)
    }

    /** The button says how many accounts want the owner, so nobody has to open it to find out. */
    fun show(state: NetworksState) {
        val wanting = state.items.count { it.needsOwner }
        accounts.text = if (wanting == 0) kit.string(R.string.accounts_open) else screen.resources.getQuantityString(R.plurals.accounts_need_attention, wanting, wanting)
        background.visibility = if (state.backgroundAllowed) View.GONE else View.VISIBLE
    }

    private fun open(intent: Intent) = screen.startActivity(intent)
}
