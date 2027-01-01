package dev.polymatheiia.pigeon

import android.app.AlertDialog
import android.graphics.Typeface
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Under a heading for each network, its accounts and the button for one more. It is filled by [show], after each load,
 * and only when something changed: a rebuilt button loses the focus.
 */
internal class AccountsList(
    private val kit: SettingsKit,
    parent: LinearLayout,
    private val showError: (Throwable?) -> Unit,
    private val reload: () -> Unit,
) {
    private val screen get() = kit.screen
    private val list = LinearLayout(screen).apply { orientation = LinearLayout.VERTICAL }.also(parent::addView)
    private var shown: NetworksState? = null

    fun show(state: NetworksState) {
        if (state == shown) return
        shown = state
        list.removeAllViews()
        for (kind in NetworkKind.entries) {
            val items = state.items.filter { it.kind == kind }.sortedBy { Accounts.number(it.network) }
            val free = state.free[kind]
            if (items.isEmpty() && free == null) continue
            kit.heading(list, kind.label)
            items.forEach(::addAccount)
            if (free != null) addAdder(kind, free, warn = kind in state.taken && kind.warnsOfMore)
        }
        state.items.filter { it.kind == null }.forEach(::addAccount)
        space()
    }

    private fun space() {
        for (i in 1 until list.childCount) {
            val view = list.getChildAt(i)
            val margin = when {
                // Buttons do not run into one, or into the banner over them.
                view is Button -> R.dimen.space_s
                // What follows an account's buttons starts the next one, so it stands further off.
                list.getChildAt(i - 1) is Button && !view.isAccessibilityHeading -> R.dimen.space_l
                else -> continue
            }
            (view.layoutParams as LinearLayout.LayoutParams).topMargin = kit.px(margin)
        }
    }

    private fun addAccount(item: NetworkItem) {
        if (item.state.stopped != "" || !item.opened) {
            list.addView(TextView(screen, null, 0, R.style.App_Banner_Danger).apply {
                text = item.stateText(screen)
                setTypeface(typeface, Typeface.BOLD)
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            })
        } else {
            kit.text(list, item.stateText(screen).toString())
        }
        item.historyText(screen)?.let { words ->
            kit.text(list, words, R.style.TextAppearance_App_Secondary).accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        if (item.history == "failed") {
            lateinit var button: Button
            // It connects anew, which the engine may make wait: the button waits with it.
            button = kit.button(list, kit.string(R.string.signal_history_retry)) {
                ask(item.network, button) { (it as EngineSource).api.retryHistory() }
            }
        }
        // A restore left this account's earlier chats in the backup, and it is not backed up until the owner chooses.
        if (item.loggedIn && BackupSettings(screen).let { it.configured && item.network in it.owed }) {
            kit.text(list, screen.getString(R.string.backup_owed, item.label))
            kit.button(list, kit.string(R.string.backup_owed_open)) { screen.startActivity(BackupActivity.intent(screen)) }
        }
        if (item.noHistory) kit.text(list, kit.string(R.string.notice), R.style.TextAppearance_App_Secondary)
        item.step?.let { addStep(item, it) }
        if (item.kind == NetworkKind.MATRIX && item.opened && item.loggedIn && item.state.stopped == "") {
            kit.button(list, kit.string(R.string.matrix_verification_of, item.label)) {
                screen.startActivity(MatrixVerifyActivity.intent(screen, item.network))
            }
        }
        // Its address, links and removal are on its own screen.
        if (item.kind == NetworkKind.SIMPLEX && item.opened) {
            kit.button(list, kit.string(R.string.sx_manage, item.label)) { openLogin(item.network) }
        }
        if (item.canLogOut) {
            lateinit var button: Button
            button = kit.button(list, kit.string(R.string.log_out_of, item.label)) { confirmLogOut(item, button) }
        }
        if (item.removable) {
            lateinit var button: Button
            fun remove() = run(button, { AccountSteps.remove(screen.applicationContext, item.network) })
            button = kit.button(list, kit.string(R.string.remove_account), description = kit.string(R.string.remove_account_of, item.label)) {
                // Nothing was ever kept for an account that was not logged in, so there is nothing to ask about.
                if (item.opened) return@button remove()
                AlertDialog.Builder(screen)
                    .setMessage(kit.string(R.string.remove_unopened_ask, item.label))
                    .setNegativeButton(kit.string(R.string.action_cancel), null)
                    .setPositiveButton(kit.string(R.string.remove_account)) { _, _ -> remove() }
                    .showThemed()
            }
        }
    }

    private fun addStep(item: NetworkItem, step: NetworkStep) {
        lateinit var button: Button
        // Several accounts can ask for the same words: a screen reader also says whose button it is.
        val spoken = if (step == NetworkStep.START_AGAIN) "${item.label}: ${item.stepText(screen)}" else null
        button = kit.button(list, item.stepText(screen), description = spoken) { take(item, step, button) }
    }

    private fun take(item: NetworkItem, step: NetworkStep, button: Button) {
        when (step) {
            NetworkStep.RECONNECT -> ask(item.network, button) { it.reconnect() }
            NetworkStep.START_AGAIN -> ask(item.network, button) { it.startAgain() }
            else -> openLogin(item.network)
        }
    }

    private fun confirmLogOut(item: NetworkItem, button: Button) {
        if (item.kind == NetworkKind.MATRIX) return askMatrixLogOut(screen, item) { logOut(item, button) }
        val telegram = item.kind == NetworkKind.TELEGRAM
        AlertDialog.Builder(screen)
            // Telegram keeps the chats on its servers, so there is less to say.
            .setMessage(kit.string(if (telegram) R.string.log_out_telegram_ask else R.string.log_out_ask, item.label))
            .setNegativeButton(kit.string(R.string.action_cancel), null)
            .setPositiveButton(kit.string(R.string.thread_log_out)) { _, _ ->
                if (telegram) ask(item.network, button) { (it as TelegramSource).session.logOut() } else logOut(item, button)
            }
            .showThemed()
    }

    private fun logOut(item: NetworkItem, button: Button) {
        val application = screen.applicationContext
        showError(null)
        button.isEnabled = false
        Engine.call(screen, { Engine.logOut(application, item.network) }) { result ->
            button.isEnabled = true
            if (screen.isDestroyed) return@call
            result.onFailure(showError)
            if (result.getOrNull() == false) {
                AlertDialog.Builder(screen)
                    .setMessage(
                        if (item.kind == NetworkKind.SIGNAL) kit.string(R.string.log_out_not_confirmed_signal)
                        else kit.string(R.string.log_out_not_confirmed, item.label),
                    )
                    .setPositiveButton(kit.string(R.string.action_ok), null)
                    .showThemed()
            }
            reload()
        }
    }

    /** Asks the engine once: the button waits for the answer. */
    private fun ask(network: String, button: Button, action: (Source) -> Unit) =
        run(button, { action(Engine.inbox(it).source(network)) })

    private fun addAdder(kind: NetworkKind, slot: String, warn: Boolean) {
        val (label, id) = when (kind) {
            NetworkKind.MESSENGER -> R.string.add_messenger to R.id.add_messenger
            NetworkKind.WHATSAPP -> R.string.add_whatsapp to R.id.add_whatsapp
            NetworkKind.INSTAGRAM -> R.string.add_instagram to R.id.add_instagram
            NetworkKind.TELEGRAM -> R.string.add_telegram to R.id.add_telegram
            NetworkKind.MATRIX -> R.string.add_matrix to R.id.add_matrix
            NetworkKind.SIMPLEX -> R.string.sx_add to R.id.sx_add
            NetworkKind.SIGNAL -> R.string.add_signal to R.id.add_signal
            NetworkKind.SMS -> error("SMS is not added here")
        }
        lateinit var button: Button
        fun add() = run(button, { AccountSteps.add(screen.applicationContext, slot) }) { openLogin(slot) }
        button = kit.button(list, kit.string(label), id) {
            if (!warn) return@button add()
            AlertDialog.Builder(screen)
                .setMessage(kit.string(R.string.add_account_warning))
                .setNegativeButton(kit.string(R.string.action_cancel), null)
                .setPositiveButton(kit.string(R.string.add_anyway)) { _, _ -> add() }
                .showThemed()
        }
    }

    /** Does the work off the main thread, once: a second tap meanwhile would do it twice. */
    private fun run(button: Button, work: (EngineApi) -> Unit, done: () -> Unit = {}) {
        showError(null)
        button.isEnabled = false
        Engine.call(screen, work) { result ->
            button.isEnabled = true
            result.fold({ done() }, showError)
            reload()
        }
    }

    private fun openLogin(slot: String) {
        runCatching { screen.startActivity(AccountSteps.login(screen, slot)) }.onFailure(showError)
    }
}
