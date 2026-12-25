package dev.polymatheiia.pigeon

import android.content.Context
import java.io.File
import org.json.JSONObject

/** Ends in a directory's name once its account was logged out of: what is in it goes, now or at the next start. */
private const val GONE = ".gone"

/**
 * Logs out of a network that has an engine and removes what this phone keeps of it. False when the network did not
 * confirm the end of the session. Messenger's engine stays, as before its first login, because it knows who is who for
 * every network; another account's engine is closed and its directory and database key go. Waits for the network.
 */
fun Engine.logOut(context: Context, network: String): Boolean {
    val application = context.applicationContext
    val session = api(application)
    // Its library has the login, and takes its own files with it: then the slot goes like any other.
    if (Accounts.kindOf(network) == NetworkKind.MATRIX) {
        val told = MatrixAccounts.session(application, network).logOut()
        drop(application, session, network)
        forgetAccount(network)
        return told
    }
    val ended = if (network == Accounts.HOME) {
        session.logOut(LOG_OUT)
    } else {
        val engine = engineOf(inbox(session), network)
        engine.logOut(LOG_OUT).also { drop(application, session, network) }
    }
    forgetAccount(network)
    return ended
}

/**
 * Removes an added account that was never logged in, without asking its network. One whose engine did not open is
 * removed all the same.
 */
fun Engine.removeAccount(context: Context, slot: String) {
    require(Accounts.kindOf(slot) != null && slot != Accounts.HOME && slot != NetworkKind.TELEGRAM.id) {
        "This account is always there."
    }
    if (slot in TelegramAccounts.extra) return removeTelegram(context, slot)
    val application = context.applicationContext
    drop(application, api(application), slot)
    forgetAccount(slot)
}

/** Closes the account's engine and removes its files and key. Until then the slot is not opened again. */
private fun Engine.drop(application: Context, session: EngineApi, network: String) {
    synchronized(slotLock(network)) {
        val source = synchronized(this) {
            val found = others.firstOrNull { it.network == network }
            others = others.filter { it.network != network }
            found
        }
        // Can take seconds, so not under the Engine's lock: every network's reads take that one.
        runCatching { source?.engine?.close() }
        runCatching { source?.close() }
        // Under it: the sweep goes through every slot, and must not meet one being added.
        synchronized(this) { LoggedOut.remove(application, network) }
        // Still under the slot's lock: an account added anew must not be forgotten.
        if (MatrixAccounts.isSlot(network)) MatrixAccounts.forget(network)
        session.forgetNetwork(network)
    }
}

/** What the app itself holds of an account that is gone or logged out; the screens are told. */
internal fun Engine.forgetAccount(network: String) {
    Accounts.forget(network)
    LoginProgress.forget(network)
    onMain {
        Pictures.forget(network)
        Drafts.forget(network)
        notifier?.forget(network)
    }
    emit(JSONObject().put("type", "state").put("network", network).put("chatID", "").toString())
}

/** The directories of accounts that were logged out of. */
internal object LoggedOut {
    /** The rename comes first and is one step: from then on the account is not added, whatever happens to the rest. */
    fun remove(context: Context, network: String) {
        val dir = File(context.filesDir, network)
        val gone = File(context.filesDir, network + GONE)
        gone.deleteRecursively()
        check(!dir.exists() || dir.renameTo(gone)) { "The files of the account could not be removed." }
        sweep(context)
        Accounts.refresh(context)
    }

    /** Removes what a log out left when it was cut short. The key first: without it the rest cannot be read. */
    fun sweep(context: Context) {
        for (network in NetworkKind.entries.flatMap(Accounts::slots) - Accounts.HOME) {
            val gone = File(context.filesDir, network + GONE)
            if (!gone.exists()) continue
            // An account added again since has a key of its own there.
            if (!File(context.filesDir, network).exists()) File(context.filesDir, "$network.key").delete()
            gone.deleteRecursively()
        }
    }
}
