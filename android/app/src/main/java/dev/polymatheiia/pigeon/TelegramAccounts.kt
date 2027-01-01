package dev.polymatheiia.pigeon

import android.content.Context

// The Telegram accounts beside the first: each has a directory, a database key and a TDLib client of its own. One
// goes once Telegram has confirmed its log out.

/** The slots of the Telegram accounts beside the first. */
internal object TelegramAccounts {
    val extra = Accounts.slots(NetworkKind.TELEGRAM) - NetworkKind.TELEGRAM.id
}

/** The added accounts, for a start of the app. What a removal that was cut short left of the others goes here. */
internal fun telegramExtraSources(context: Context): List<((SourceEvent) -> Unit) -> Source> {
    for (slot in TelegramAccounts.extra) {
        if (!Accounts.isAdded(context, slot)) runCatching { LoggedOut.discard(context, slot) }
    }
    return TelegramAccounts.extra.filter { Accounts.isAdded(context, it) }.map { recorded(context, it, Engine.factoryOf(NetworkKind.TELEGRAM)(context, it)) }
}

/** [addAccount] for a Telegram account beside the first. Opens TDLib: not on the main thread. */
fun Engine.addTelegram(context: Context, slot: String) {
    require(slot in TelegramAccounts.extra) { "unknown account" }
    addAccount(context, slot)
}

/** [removeAccount] for a Telegram account beside the first. Waits for TDLib: not on the main thread. */
fun Engine.removeTelegram(context: Context, slot: String) {
    require(slot in TelegramAccounts.extra) { "unknown account" }
    removeAccount(context, slot)
}

/**
 * The log out of [source]'s account has finished: one added since the first is removed, the first stays, logged out,
 * with nothing of that account. Called on the session's thread, so the work goes to another.
 */
internal fun Engine.removeLoggedOut(context: Context, source: TelegramSource) {
    calls.execute {
        runCatching {
            val session = api(context)
            if (source.network !in TelegramAccounts.extra) forgetFirstTelegram(context, source)
            // Not one that was removed, or added anew, since.
            else if (drop(context, session, source.network, only = source)) forgetAccount(source.network)
        }
    }
}

private fun Engine.forgetFirstTelegram(context: Context, source: TelegramSource) {
    // Another account has logged in since: what there is now is its own.
    if (source.session.auth.auth == TgAuth.READY) return
    // Before the network is forgotten: a read of the old chats would tell the engine of them again.
    source.forgetLogin()
    snapshot.changed(source.network)
    api(context).forgetNetwork(source.network)
    forgetAccount(source.network)
    source.session.loggedOutAndCleared()
}
