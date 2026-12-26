package dev.polymatheiia.pigeon

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.File

/** SimpleX accounts: the slots the owner added, each with its own database, key and core. */
object Simplex {
    /** Tests put a fake core here. */
    @Volatile var testCore: ((String) -> SxTransport)? = null

    /** And here the one a profile is moved in with, which opens a path with a key. */
    @Volatile var testImport: ((String, String) -> SxTransport)? = null

    /** Whether SimpleX is offered at all: the build and the phone have the core. */
    val available: Boolean get() = testCore != null || SimplexNative.present

    fun isSlot(network: String) = Accounts.kindOf(network) == NetworkKind.SIMPLEX

    /** The source of a slot, its session started. */
    fun source(context: Context, slot: String, emit: (SourceEvent) -> Unit): SimplexSource {
        val app = context.applicationContext
        val dir = Accounts.dir(app, slot)
        val session = SimplexSession(slot, dir, { testCore?.invoke(slot) ?: NativeSx.open(File(dir, DATABASE).path, key(app, slot)) }, emit)
        val source = SimplexSource(session, app) { chatID, isGroup ->
            Engine.call(app, { api -> api.linkChat(slot, chatID, isGroup) }) {}
        }
        watchNetwork(app, session)
        source.emit = emit
        session.start()
        return source
    }

    /** The core is told when the phone's connection changes, so that it connects again without waiting. */
    private fun watchNetwork(context: Context, session: SimplexSession) {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, can: NetworkCapabilities) {
                val type = when {
                    can.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    can.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                    can.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                    else -> "other"
                }
                session.networkChanged(type, true)
            }

            override fun onLost(network: Network) = session.networkChanged("none", false)
        }
        runCatching {
            manager.registerDefaultNetworkCallback(callback)
            session.closing = { runCatching { manager.unregisterNetworkCallback(callback) } }
        }
    }

    /** The core takes the key as text. */
    internal fun key(context: Context, slot: String) =
        keyText(File(context.filesDir, "$slot.key"), File(Accounts.dir(context, slot), DATABASE + "_chat.db"))

    internal fun keyText(keyFile: File, database: File): String {
        val bytes = DatabaseKey.load(keyFile, database)
        return try {
            bytes.joinToString("") { "%02x".format(it) }
        } finally {
            bytes.fill(0)
        }
    }

    internal const val DATABASE = "sx"
}

/** The account of a slot, started. */
internal fun simplexAccount(context: Context, slot: String): ((SourceEvent) -> Unit) -> Source = { emit -> Simplex.source(context, slot, emit) }

/** A source for each added account; none where there is no core. */
fun simplexSources(context: Context): List<((SourceEvent) -> Unit) -> Source> =
    if (!Simplex.available) emptyList() else Accounts.added(context, NetworkKind.SIMPLEX).map { simplexAccount(context, it) }

/**
 * Removes the profile and everything of it from this phone. SimpleX keeps no copy anywhere: only what a backup folder
 * already holds of it stays. Contacts are not told.
 */
fun Engine.removeSimplex(context: Context, slot: String) {
    require(Simplex.isSlot(slot)) { "unknown account" }
    removeAccount(context, slot)
    SimplexBackup.clear(context, slot)
}

/**
 * Puts what [move] brought into its account, which has no profile. It is not started: it waits for
 * [SimplexSession.confirmMove].
 */
fun Engine.moveInSimplex(context: Context, move: SimplexMove) {
    val application = context.applicationContext
    api(application)
    val slot = move.slot
    synchronized(slotLock(slot)) {
        val there = synchronized(this) {
            val found = others.firstOrNull { it.network == slot } as SimplexSource?
            val empty = found?.session?.run { userID == 0L && state.phase == SxPhase.NEEDS_PROFILE }
                ?: !File(Accounts.dir(application, slot), Simplex.DATABASE + "_chat.db").exists()
            check(empty) { "There is a profile in this account already." }
            others = others.filter { it.network != slot }
            found
        }
        val tor = there?.session?.tor == true
        // Waits for the core, so not under the Engine's lock.
        there?.close()
        synchronized(this) {
            try {
                move.install(tor)
            } finally {
                others = others + Simplex.source(application, slot, emit).also { inForeground(it) }
            }
        }
    }
}
