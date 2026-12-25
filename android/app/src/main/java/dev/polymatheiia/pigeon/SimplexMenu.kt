package dev.polymatheiia.pigeon

import android.app.AlertDialog

/** The seconds a disappearing timer can be set to here, 0 for off, with their words. */
private val TIMERS = listOf(
    0 to R.string.sx_timer_off,
    30 to R.string.sx_timer_30s,
    300 to R.string.sx_timer_5m,
    3600 to R.string.sx_timer_1h,
    28800 to R.string.sx_timer_8h,
    86400 to R.string.sx_timer_1d,
    604800 to R.string.sx_timer_1w,
)

/**
 * What a thread's menu offers for the SimpleX chats in it: nothing for a thread without one. Where there are several,
 * each entry says which it is for, in the words of [describe].
 */
internal fun simplexMenu(
    screen: ThemedActivity, chats: List<ChatKey>, describe: (ChatKey) -> String, showError: (Throwable?) -> Unit,
): List<Pair<String, () -> Unit>> {
    val simplex = chats.filter { Simplex.isSlot(it.network) }
    return simplex.flatMap { key ->
        val menu = SimplexChatMenu(screen, key, showError)
        val items = when (key.id.firstOrNull()) {
            '@' -> listOf(
                screen.getString(R.string.sx_verify) to menu::verify,
                screen.getString(R.string.sx_timer) to menu::timer,
            )
            '#' -> listOf(screen.getString(R.string.sx_leave) to menu::leave)
            else -> emptyList()
        }
        if (simplex.size == 1) items
        else items.map { (title, act) -> screen.getString(R.string.sx_menu_of, describe(key), title) to act }
    }
}

/** The menu of a SimpleX group's thread: a group is linked to no person, so it has only what is SimpleX's. */
internal fun showSimplexMenu(screen: ThemedActivity, key: ChatKey, showError: (Throwable?) -> Unit) {
    val items = simplexMenu(screen, listOf(key), { "" }, showError)
    AlertDialog.Builder(screen)
        .setItems(items.map { it.first }.toTypedArray()) { _, which -> items[which].second() }
        .showThemed()
}

/** The dialogs about one SimpleX chat: its security code, the disappearing timer, leaving a group. */
internal class SimplexChatMenu(
    private val screen: ThemedActivity,
    private val key: ChatKey,
    private val showError: (Throwable?) -> Unit,
) {
    fun verify() = ask({ it.securityCode(key.id) }) { source, code ->
        val grouped = code.code.chunked(5).chunked(4).joinToString("\n") { it.joinToString(" ") }
        val state = screen.getString(if (code.verified) R.string.sx_verified else R.string.sx_not_verified)
        AlertDialog.Builder(screen)
            .setTitle(screen.getString(R.string.sx_code_title))
            .setMessage("$grouped\n\n${screen.getString(R.string.sx_code_compare)}\n\n$state")
            .setNegativeButton(screen.getString(R.string.action_cancel), null)
            .setPositiveButton(screen.getString(if (code.verified) R.string.sx_unverify else R.string.sx_mark_verified)) { _, _ ->
                act { source.setVerified(key.id, if (code.verified) null else code.code) }
            }
            .showThemed()
    }

    fun timer() = ask({ it.timer(key.id) }) { source, now ->
        val labels = TIMERS.map { screen.getString(it.second) }.toTypedArray()
        AlertDialog.Builder(screen)
            .setTitle(screen.getString(R.string.sx_timer))
            .setSingleChoiceItems(labels, TIMERS.indexOfFirst { it.first == now }) { dialog, which ->
                dialog.dismiss()
                act { source.setTimer(key.id, TIMERS[which].first) }
            }
            .showThemed()
    }

    fun leave() {
        AlertDialog.Builder(screen)
            .setMessage(screen.getString(R.string.sx_leave_ask))
            .setNegativeButton(screen.getString(R.string.action_cancel), null)
            .setPositiveButton(screen.getString(R.string.sx_leave)) { _, _ ->
                showError(null)
                Engine.call(screen, { (Engine.inbox(it).source(key.network) as SimplexSource).leaveGroup(key.id) }) { result ->
                    result.onFailure(showError)
                }
            }
            .showThemed()
    }

    private fun <T> ask(question: (SimplexSource) -> T, show: (SimplexSource, T) -> Unit) {
        showError(null)
        Engine.call(screen, { api -> (Engine.inbox(api).source(key.network) as SimplexSource).let { it to question(it) } }) { result ->
            if (screen.isDestroyed) return@call
            result.fold({ (source, answer) -> show(source, answer) }, showError)
        }
    }

    private fun act(action: () -> Unit) {
        Engine.call(screen, { action() }) { result -> result.onFailure(showError) }
    }
}
