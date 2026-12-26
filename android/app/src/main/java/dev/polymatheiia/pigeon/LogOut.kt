package dev.polymatheiia.pigeon

import android.content.Context
import java.io.File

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
 * Removes an added account without asking its network: one that was never logged in, or whose engine did not open. A
 * Telegram account that is logged in is logged out first, and goes once Telegram has confirmed that.
 */
fun Engine.removeAccount(context: Context, slot: String) {
    require(Accounts.kindOf(slot) != null && !Accounts.builtIn(slot)) { "This account is always there." }
    val application = context.applicationContext
    val session = api(application)
    val telegram = others.firstOrNull { it.network == slot } as? TelegramSource
    if (telegram != null && telegram.session.auth.auth == TgAuth.READY) return telegram.session.logOut()
    val remove = {
        drop(application, session, slot)
        forgetAccount(slot)
    }
    // A backup of a SimpleX profile reads its files: it is stopped and waited for first.
    if (!Simplex.isSlot(slot)) return remove()
    SimplexBackup.removing(slot) {
        remove()
        SimplexBackup.clear(application, slot)
    }
}

/**
 * The end of an account beside the session's own: its source is taken out and closed, its files and key go, and
 * Messenger's engine forgets it. Under the slot's lock throughout, so that an account added anew is not forgotten, and
 * the slot is not opened again until then. With [only], nothing happens, and it is false, unless that is still the
 * slot's source.
 */
internal fun Engine.drop(context: Context, session: EngineApi, slot: String, only: Source? = null): Boolean {
    synchronized(slotLock(slot)) {
        val source = synchronized(this) {
            val found = others.firstOrNull { it.network == slot }
            if (only != null && found !== only) return false
            others = others.filter { it.network != slot }
            found
        }
        // Can take seconds, so not under the Engine's lock: every network's reads take that one.
        if (source is TelegramSource) {
            runCatching { source.shutDown() }
        } else {
            runCatching { source?.engine?.close() }
            runCatching { source?.close() }
        }
        // TDLib's files can be many, so they go without the Engine's lock. The others' removal sweeps every slot, and
        // must not meet one being added, so it takes it.
        if (slot in TelegramAccounts.extra) LoggedOut.discard(context, slot)
        else synchronized(this) { LoggedOut.remove(context, slot) }
        if (MatrixAccounts.isSlot(slot)) MatrixAccounts.forget(slot)
        session.forgetNetwork(slot)
    }
    return true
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
    announce(network)
}

/** The directories of accounts that were logged out of. */
internal object LoggedOut {
    /**
     * Removes the files and key of one slot. The rename comes first and is one step: from then on the account is not
     * added, whatever happens to the rest. The key goes before the files, which cannot be read without it.
     */
    fun discard(context: Context, slot: String) {
        val dir = File(context.filesDir, slot)
        val gone = File(context.filesDir, slot + GONE)
        gone.deleteRecursively()
        check(!dir.exists() || dir.renameTo(gone)) { "The files of the account could not be removed." }
        File(context.filesDir, "$slot.key").delete()
        gone.deleteRecursively()
        Accounts.forget(slot)
        Accounts.refresh(context)
    }

    /** [discard], and what earlier removals left. */
    fun remove(context: Context, slot: String) {
        discard(context, slot)
        sweep(context)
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
