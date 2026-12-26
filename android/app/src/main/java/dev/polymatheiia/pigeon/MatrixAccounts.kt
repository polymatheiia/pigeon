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
    fun source(context: Context, slot: String, emit: (SourceEvent) -> Unit): MatrixSource {
        val session = session(context, slot)
        val settings = AppSettings(context)
        val source = MatrixSource(session, slot, { settings.matrixReadReceipts }, { settings.matrixTyping })
        source.emit = emit
        source.connect()
        return source
    }

    /** The slot was given up: the account added there next starts with a session of its own. */
    fun forget(slot: String) {
        sessions.remove(slot)?.close()
    }

    private fun dir(context: Context, slot: String) = File(context.filesDir, slot)

    private fun rust(context: Context, slot: String, server: String): MatrixGateway {
        val dir = dir(context, slot)
        val key = DatabaseKey.load(File(context.filesDir, "$slot.key"), File(dir, "data/matrix-sdk-crypto.sqlite3"))
        return RustMatrixGateway(context, server, dir, key, AppSettings(context).matrixOnlyVerified)
    }

    internal fun useForTests(fake: ((Context, String, String) -> MatrixGateway)?) {
        sessions.values.forEach { it.close() }
        sessions.clear()
        gateway = fake ?: ::rust
    }
}
