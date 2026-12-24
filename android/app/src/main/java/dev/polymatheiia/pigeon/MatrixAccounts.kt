package dev.polymatheiia.pigeon

import android.content.Context
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** The Matrix sessions of the process, one for each slot, so that the screens and the inbox use the same client. */
object MatrixAccounts {
    private val sessions = ConcurrentHashMap<String, MatrixSession>()

    /** Makes the client of a slot. Tests put a fake here. */
    var gateway: (Context, String, String) -> MatrixGateway = ::rust
        private set

    /** Only a Matrix slot has one: a sign-in wipes the slot's directory, which for another network holds its login. */
    fun session(context: Context, slot: String): MatrixSession = sessions.getOrPut(slot) {
        require(isSlot(slot)) { "Not a Matrix account" }
        val app = context.applicationContext
        MatrixSession(app, dir(app, slot)) { server -> gateway(app, slot, server) }
    }

    fun isSlot(slot: String) = Accounts.kindOf(slot) == NetworkKind.MATRIX

    /** The source of a slot's account. It goes on with the kept login, off the caller's thread: that asks the server. */
    fun source(context: Context, slot: String, label: String, emit: (String) -> Unit): MatrixSource {
        val session = session(context, slot)
        val source = MatrixSource(session, slot, label)
        source.emit = emit
        Thread({ runCatching { session.resume() } }, "matrix-resume-$slot").start()
        return source
    }

    /** The accounts the owner added, each made from the function it reports changes to. */
    fun factories(context: Context): List<((String) -> Unit) -> Source> {
        val app = context.applicationContext
        return Accounts.added(app, NetworkKind.MATRIX).map { slot -> { emit: (String) -> Unit -> source(app, slot, Accounts.name(slot), emit) } }
    }

    /**
     * Logs a slot's account out and gives the slot up. If the server cannot be told, nothing is removed and the reason
     * is thrown. Not for the main thread. The inbox keeps the closed source until it is made again.
     */
    fun remove(context: Context, slot: String) {
        session(context, slot).logOut()
        dir(context, slot).deleteRecursively()
        File(context.filesDir, "$slot.key").delete()
        sessions.remove(slot)
    }

    private fun dir(context: Context, slot: String) = File(context.filesDir, slot)

    private fun rust(context: Context, slot: String, server: String): MatrixGateway {
        val dir = dir(context, slot)
        val key = DatabaseKey.load(File(context.filesDir, "$slot.key"), File(dir, "data/matrix-sdk-crypto.sqlite3"))
        return RustMatrixGateway(context, server, dir, key)
    }

    internal fun useForTests(fake: ((Context, String, String) -> MatrixGateway)?) {
        sessions.values.forEach { it.close() }
        sessions.clear()
        gateway = fake ?: ::rust
    }
}

/** Adds the account of a slot and makes its source now, as a start would. It is signed in from its own screen. */
fun Engine.addMatrix(context: Context, slot: String) = synchronized(this) {
    val application = context.applicationContext
    // The session first: a failure to open it stays.
    api(application)
    Accounts.mark(application, slot)
    if (others.none { it.network == slot }) {
        others = others + MatrixAccounts.source(application, slot, Accounts.name(slot), emit).also { inForeground(it) }
    }
}
