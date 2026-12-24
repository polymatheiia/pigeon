package dev.polymatheiia.pigeon

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Each network, how it is, and the one step it asks for; then what can be added, and the screens about chats and data.
 * It is filled by [show], after each load, and only when something changed: a rebuilt button loses the focus.
 */
internal class NetworksSection(
    private val kit: SettingsKit,
    private val showError: (Throwable?) -> Unit,
    private val reload: () -> Unit,
) : SettingsSection {
    private lateinit var networks: LinearLayout
    private var shown: NetworksState? = null
    private val screen get() = kit.screen

    override fun build(column: LinearLayout) {
        kit.heading(column, kit.string(R.string.networks))
        column.addView(TextView(screen, null, 0, R.style.App_Banner_Danger).apply {
            id = R.id.error
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            setTextIsSelectable(true)
            visibility = View.GONE
        })
        networks = LinearLayout(screen).apply { orientation = LinearLayout.VERTICAL }
        column.addView(networks)
        kit.heading(column, kit.string(R.string.settings_chats_and_data))
        val links = FlowRow(screen)
        kit.button(links, kit.string(R.string.suggestions), R.id.suggestions) { open(Intent(screen, SuggestionsActivity::class.java)) }
        kit.button(links, kit.string(R.string.folders_open), R.id.folders_open) { open(FolderEditorActivity.intent(screen)) }
        kit.button(links, kit.string(R.string.backup_open), R.id.backup_open) { open(Intent(screen, BackupActivity::class.java)) }
        kit.button(links, kit.string(R.string.show_log), R.id.show_log) { open(Intent(screen, LogActivity::class.java)) }
        column.addView(links)
    }

    fun show(state: NetworksState) {
        if (state == shown) return
        shown = state
        networks.removeAllViews()
        for (item in state.items) addNetwork(item)
        state.freeSlot?.let { slot ->
            adder(R.string.add_whatsapp, R.id.add_whatsapp, { Engine.addWhatsApp(it, slot) }) { WhatsAppLoginActivity.intent(screen, slot) }
        }
        if (!state.instagramAdded) {
            adder(R.string.add_instagram, R.id.add_instagram, { Engine.addInstagram(it) }) { LoginActivity.intent(screen, InstagramAccount.NETWORK) }
        }
        Accounts.free(screen, NetworkKind.SIMPLEX)?.takeIf { Simplex.available }?.let { slot -> adder(R.string.sx_add, R.id.sx_add, { Engine.addSimplex(it, slot) }) { SimplexLoginActivity.intent(screen, slot) } }
        if (!state.backgroundAllowed) {
            kit.button(networks, kit.string(R.string.allow_background), R.id.allow_background) {
                open(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${screen.packageName}")))
            }
        }
        // Neither the buttons nor a banner and its button run into one.
        for (i in 1 until networks.childCount) (networks.getChildAt(i).layoutParams as LinearLayout.LayoutParams).topMargin = kit.px(R.dimen.space_s)
    }

    private fun addNetwork(item: NetworkItem) {
        if (item.state.stopped != "") {
            networks.addView(TextView(screen, null, 0, R.style.App_Banner_Danger).apply {
                text = item.stateText(screen)
                setTypeface(typeface, Typeface.BOLD)
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            })
        } else {
            kit.text(networks, item.stateText(screen).toString())
        }
        if (item.noHistory) kit.text(networks, kit.string(R.string.notice), R.style.TextAppearance_App_Secondary)
        item.step?.let { addStep(item, it) }
        if (Simplex.isSlot(item.network)) kit.button(networks, kit.string(R.string.sx_manage, item.label)) { open(SimplexLoginActivity.intent(screen, item.network)) }
        if (item.canLogOut) {
            lateinit var button: Button
            button = kit.button(networks, kit.string(R.string.log_out_of, item.label)) { confirmLogOut(item, button) }
        }
    }

    private fun addStep(item: NetworkItem, step: NetworkStep) {
        lateinit var button: Button
        // Several networks can ask for the same words: a screen reader also says whose button it is.
        val spoken = if (step == NetworkStep.START_AGAIN) "${item.label}: ${item.stepText(screen)}" else null
        button = kit.button(networks, item.stepText(screen), description = spoken) { take(item, step, button) }
    }

    private fun take(item: NetworkItem, step: NetworkStep, button: Button) {
        when (step) {
            NetworkStep.RECONNECT -> ask(item.network, button) { it.reconnect() }
            NetworkStep.START_AGAIN -> ask(item.network, button) { it.startAgain() }
            else -> open(
                when (item.network) {
                    "telegram" -> Intent(screen, TelegramLoginActivity::class.java)
                    in WhatsAppAccounts.slots -> WhatsAppLoginActivity.intent(screen, item.network)
                    in Accounts.slots(NetworkKind.SIMPLEX) -> SimplexLoginActivity.intent(screen, item.network)
                    else -> LoginActivity.intent(screen, item.network)
                },
            )
        }
    }

    private fun confirmLogOut(item: NetworkItem, button: Button) {
        val telegram = item.network == "telegram"
        AlertDialog.Builder(screen)
            .setMessage(if (telegram) kit.string(R.string.thread_log_out_of_telegram) else kit.string(R.string.log_out_ask, item.label))
            .setNegativeButton(kit.string(R.string.action_cancel), null)
            .setPositiveButton(kit.string(R.string.thread_log_out)) { _, _ ->
                if (telegram) ask(item.network, button) { (it as TelegramSource).session.logOut() } else logOut(item, button)
            }
            .showThemed()
    }

    private fun logOut(item: NetworkItem, button: Button) {
        showError(null)
        button.isEnabled = false
        val application = screen.applicationContext
        Engine.call(screen, { Engine.logOut(application, item.network) }) { result ->
            button.isEnabled = true
            if (screen.isDestroyed) return@call
            result.onFailure(showError)
            if (result.getOrNull() == false) {
                AlertDialog.Builder(screen)
                    .setMessage(kit.string(R.string.log_out_not_confirmed, item.label))
                    .setPositiveButton(kit.string(R.string.action_ok), null)
                    .showThemed()
            }
            reload()
        }
    }

    /** Asks the engine once: the button waits for the answer. */
    private fun ask(network: String, button: Button, action: (Source) -> Unit) {
        showError(null)
        button.isEnabled = false
        Engine.call(screen, { action(Engine.inbox(it).source(network)) }) { result ->
            button.isEnabled = true
            result.onFailure(showError)
            reload()
        }
    }

    /** A button that adds an account and opens its login. Once: a second tap meanwhile would open the screen twice. */
    private fun adder(label: Int, id: Int, add: (android.content.Context) -> Unit, login: () -> Intent) {
        lateinit var button: Button
        button = kit.button(networks, kit.string(label), id) {
            button.isEnabled = false
            Engine.call(screen, { add(screen.applicationContext) }) { result ->
                button.isEnabled = true
                result.fold({ open(login()) }, showError)
                reload()
            }
        }
    }

    private fun open(intent: Intent) = screen.startActivity(intent)
}
