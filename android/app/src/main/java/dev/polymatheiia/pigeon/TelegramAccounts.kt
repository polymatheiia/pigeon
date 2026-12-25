package dev.polymatheiia.pigeon

import android.content.Context
import org.json.JSONObject
import java.io.File

// The Telegram accounts beside the first: each has a directory, a database key and a TDLib client of its own.

/** How an added account's source is made. Tests put one over a fake TDLib here. */
internal object TelegramAccounts {
    private val standard: (Context, String) -> (((String) -> Unit) -> Source) = { context, slot ->
        { emit -> telegramSource(context, slot, emit) }
    }

    var factory = standard

    fun reset() {
        factory = standard
    }

    val extra = Accounts.slots(NetworkKind.TELEGRAM) - NetworkKind.TELEGRAM.id

    /** One for each slot: whoever opens or removes its directory holds it. Taken before the Engine's lock, never after. */
    val locks = extra.associateWith { Any() }

    /** The key goes before the files, which cannot be read without it. The rename takes the marker away in one step. */
    fun discard(context: Context, slot: String) {
        val dir = Accounts.dir(context, slot)
        val gone = File(context.filesDir, "$slot.gone")
        gone.deleteRecursively()
        check(!dir.exists() || dir.renameTo(gone)) { "The files of the account could not be removed." }
        File(context.filesDir, "$slot.key").delete()
        gone.deleteRecursively()
        Accounts.forget(slot)
        Accounts.refresh(context)
    }
}

/** The added accounts, for a start of the app. What a removal that was cut short left of the others goes here. */
internal fun telegramExtraSources(context: Context): List<((String) -> Unit) -> Source> {
    for (slot in TelegramAccounts.extra) {
        if (!Accounts.isAdded(context, slot)) runCatching { TelegramAccounts.discard(context, slot) }
    }
    return TelegramAccounts.extra.filter { Accounts.isAdded(context, it) }.map { TelegramAccounts.factory(context, it) }
}

/** Adds the account and opens its source now, as a start would. Opens TDLib: not on the main thread. */
fun Engine.addTelegram(context: Context, slot: String) {
    require(slot in TelegramAccounts.extra) { "unknown account" }
    val application = context.applicationContext
    // The session first: a failure to open it stays.
    api(application)
    // A removal of the slot that is under way finishes first.
    synchronized(TelegramAccounts.locks.getValue(slot)) {
        synchronized(this) {
            if (others.none { it.network == slot }) {
                if (!Accounts.isAdded(application, slot)) TelegramAccounts.discard(application, slot)
                val source = TelegramAccounts.factory(application, slot)(emit)
                // Marked once it is open: a build without Telegram adds nothing.
                Accounts.mark(application, slot)
                others = others + source.also { inForeground(it) }
            }
        }
    }
    telegramChanged(slot)
}

/**
 * Removes an account beside the first, with what this phone keeps of it. One that is logged in is logged out first, and
 * goes once Telegram has confirmed that. Waits for TDLib: not on the main thread.
 */
fun Engine.removeTelegram(context: Context, slot: String) {
    require(slot in TelegramAccounts.extra) { "unknown account" }
    val application = context.applicationContext
    api(application)
    val source = others.firstOrNull { it.network == slot } as? TelegramSource
    if (source != null && source.session.auth.auth == TgAuth.READY) source.session.logOut() else dropTelegram(application, slot)
}

/**
 * The log out of [source]'s account has finished: one added since the first is removed, the first stays, logged out,
 * with nothing of that account. Called on the session's thread, so the work goes to another.
 */
internal fun Engine.removeLoggedOut(context: Context, source: TelegramSource) {
    calls.execute {
        runCatching {
            api(context)
            if (source.network in TelegramAccounts.extra) dropTelegram(context, source.network, only = source)
            else forgetFirstTelegram(context, source)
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
}

/** With [only], nothing happens unless that is still the slot's source: it was not removed, or added anew, since. */
private fun Engine.dropTelegram(context: Context, slot: String, only: Source? = null) {
    synchronized(TelegramAccounts.locks.getValue(slot)) {
        val source = synchronized(this) {
            val found = others.firstOrNull { it.network == slot }
            if (only != null && found !== only) return
            others = others.filter { it.network != slot }
            found
        }
        // Waits for TDLib, so not under the Engine's lock: every network's reads take that one.
        runCatching { if (source is TelegramSource) source.shutDown() else source?.close() }
        TelegramAccounts.discard(context, slot)
        // Still under the slot's lock: an account added anew must not be forgotten.
        api(context).forgetNetwork(slot)
    }
    LoginProgress.forget(slot)
    onMain {
        Pictures.forget(slot)
        Drafts.forget(slot)
        notifier?.forget(slot)
    }
    telegramChanged(slot)
}

private fun Engine.telegramChanged(slot: String) =
    emit(JSONObject().put("type", "state").put("network", slot).put("chatID", "").toString())
