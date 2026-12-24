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

    /** Whether SimpleX is offered at all: the build and the phone have the core. */
    val available: Boolean get() = testCore != null || SimplexNative.present

    fun isSlot(network: String) = Accounts.kindOf(network) == NetworkKind.SIMPLEX

    /** The source of a slot, its session started. */
    fun source(context: Context, slot: String, emit: (String) -> Unit): SimplexSource {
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
    private fun key(context: Context, slot: String): String {
        val database = File(Accounts.dir(context, slot), DATABASE + "_chat.db")
        val bytes = DatabaseKey.load(File(context.filesDir, "$slot.key"), database)
        return try {
            bytes.joinToString("") { "%02x".format(it) }
        } finally {
            bytes.fill(0)
        }
    }

    /** Deletes what a removal left when it was cut short. The key first: without it the rest cannot be read. */
    fun sweep(context: Context) {
        for (slot in Accounts.slots(NetworkKind.SIMPLEX)) {
            val gone = File(context.filesDir, slot + GONE)
            if (!gone.exists()) continue
            // An account added again since has a key of its own.
            if (!Accounts.isAdded(context, slot)) File(context.filesDir, "$slot.key").delete()
            gone.deleteRecursively()
        }
    }

    /** The rename is one step: from then on the account is not added, whatever happens to the rest. */
    internal fun remove(context: Context, slot: String) {
        val dir = Accounts.dir(context, slot)
        val gone = File(context.filesDir, slot + GONE)
        gone.deleteRecursively()
        check(!dir.exists() || dir.renameTo(gone)) { "The files of the account could not be removed." }
        sweep(context)
    }

    private const val DATABASE = "sx"
    private const val GONE = ".gone"
}

/** A source for each added account; none where there is no core. */
fun simplexSources(context: Context): List<((String) -> Unit) -> Source> {
    Simplex.sweep(context)
    if (!Simplex.available) return emptyList()
    return Accounts.added(context, NetworkKind.SIMPLEX).map { slot -> { emit -> Simplex.source(context, slot, emit) } }
}

/** Adds the account and starts it now, as a start of the app would. */
fun Engine.addSimplex(context: Context, slot: String) = synchronized(this) {
    val application = context.applicationContext
    // The session first: a failure to open it stays.
    api(application)
    Accounts.mark(application, slot)
    if (others.none { it.network == slot }) {
        others = others + Simplex.source(application, slot, emit).also { inForeground(it) }
    }
}

/**
 * Removes the profile and everything of it from this phone. SimpleX keeps no copy anywhere, so it cannot be had back;
 * contacts are not told.
 */
fun Engine.removeSimplex(context: Context, slot: String) {
    require(Simplex.isSlot(slot)) { "unknown account" }
    val application = context.applicationContext
    val session = api(application)
    synchronized(this) {
        val gone = others.firstOrNull { it.network == slot }
        others = others.filter { it.network != slot }
        gone?.close()
        Simplex.remove(application, slot)
    }
    session.forgetNetwork(slot)
    LoginProgress.forget(slot)
    onMain {
        Pictures.forget(slot)
        Drafts.forget(slot)
        notifier?.forget(slot)
    }
    emit(org.json.JSONObject().put("type", "state").put("network", slot).put("chatID", "").toString())
}
