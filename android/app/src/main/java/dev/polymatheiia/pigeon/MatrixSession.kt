package dev.polymatheiia.pigeon

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * One Matrix account: its directory, its login and why it stopped. The login is kept sealed, and a login that the
 * server ended is never tried again by itself.
 *
 * [open] makes the SDK's client for a server address, on stores in [dir] that are encrypted with this account's key.
 */
class MatrixSession(
    val context: Context,
    val dir: File,
    private val open: (server: String) -> MatrixGateway,
) {
    private val listeners = CopyOnWriteArrayList<MatrixListener>()
    private val saved = File(dir, "session" + Vault.SUFFIX)
    private val ended = File(dir, "ended")

    @Volatile var gateway: MatrixGateway? = null
        private set

    val userID: String? get() = runCatching { gateway?.saved()?.userID }.getOrNull()

    /** Why this account stopped, until the next login. "" while it runs or never did. */
    fun stoppedReason(): String = runCatching { ended.takeIf { it.isFile }?.readText()?.trim() }.getOrNull().orEmpty()

    /** A login is kept on this phone, whether or not it could be gone on with. */
    val kept: Boolean get() = saved.isFile

    val loggedIn: Boolean get() = gateway != null && stoppedReason().isEmpty()

    fun listen(listener: MatrixListener) {
        listeners.add(listener)
    }

    fun unlisten(listener: MatrixListener) {
        listeners.remove(listener)
    }

    /** Goes on with the login that is kept, if there is one and the server has not ended it. */
    @Synchronized
    fun resume() {
        if (gateway != null || !saved.isFile || stoppedReason().isNotEmpty()) return
        val login = read()
        val made = open(login.homeserver).also { it.listener = relay }
        try {
            made.restore(login)
            gateway = made
            made.start()
        } catch (e: Exception) {
            gateway = null
            runCatching { made.close() }
            throw e
        }
    }

    /**
     * A client for a server the owner is about to sign in to. Stores of an earlier login are of no use to a new device
     * and are wiped first.
     */
    @Synchronized
    fun begin(server: String): MatrixGateway {
        // A kept login that was not gone on with yet would be wiped too.
        check(!kept || stoppedReason().isNotEmpty()) { "This account is signed in" }
        gateway?.close()
        gateway = null
        wipe()
        dir.mkdirs()
        return open(server).also {
            it.listener = relay
            pending = it
        }
    }

    private var pending: MatrixGateway? = null

    /** The login on [made] went through: it is saved and the sync starts. */
    @Synchronized
    fun finish(made: MatrixGateway) {
        check(made === pending) { "That sign-in was given up" }
        write(made.saved())
        ended.delete()
        pending = null
        gateway = made
        made.start()
        listeners.forEach { it.signedIn() }
    }

    /** Gives up a sign-in that was not finished. */
    @Synchronized
    fun abandon() {
        runCatching { pending?.close() }
        pending = null
    }

    /**
     * The owner's own logout. What this phone keeps goes whether or not the server can be told, as with the other
     * networks; false when it did not confirm.
     */
    @Synchronized
    fun logOut(): Boolean {
        // A login the server ended for good leaves nothing to tell it.
        var told = stoppedReason() == HARD || !kept
        if (!told) runCatching {
            resume()
            gateway?.let {
                it.logout()
                told = true
            }
        }
        close()
        wipe()
        return told
    }

    @Synchronized
    fun close() {
        abandon()
        runCatching { gateway?.close() }
        gateway = null
    }

    private fun wipe() {
        for (name in listOf("session" + Vault.SUFFIX, "ended", "data", "cache", "media", "plain")) File(dir, name).deleteRecursively()
    }

    private fun read(): MatrixSaved {
        val json = JSONObject(Vault.open(context, saved).stream().use { it.readBytes() }.toString(Charsets.UTF_8))
        return MatrixSaved(
            json.getString("access"),
            json.optString("refresh").ifEmpty { null },
            json.getString("user"),
            json.getString("device"),
            json.getString("server"),
            json.optString("oauth").ifEmpty { null },
        )
    }

    private fun write(login: MatrixSaved) {
        val json = JSONObject()
            .put("access", login.accessToken)
            .put("refresh", login.refreshToken.orEmpty())
            .put("user", login.userID)
            .put("device", login.deviceID)
            .put("server", login.homeserver)
            .put("oauth", login.oauthData.orEmpty())
        dir.mkdirs()
        Vault.write(context, saved) { it.write(json.toString().toByteArray()) }
    }

    /** What the SDK says goes to every listener; what concerns the login itself is handled first. */
    private val relay = object : MatrixListener {
        override fun roomsChanged() = listeners.forEach { it.roomsChanged() }
        override fun timelineChanged(roomID: String) = listeners.forEach { it.timelineChanged(roomID) }
        override fun notification(roomID: String, eventID: String) = listeners.forEach { it.notification(roomID, eventID) }
        override fun identityChanged(roomID: String, userID: String) = listeners.forEach { it.identityChanged(roomID, userID) }
        override fun verification(step: MatrixVerification) = listeners.forEach { it.verification(step) }

        override fun savedChanged(saved: MatrixSaved) {
            // Before the login is finished [finish] writes it.
            if (this@MatrixSession.saved.isFile) write(saved)
        }

        override fun signedOut(soft: Boolean) {
            runCatching {
                dir.mkdirs()
                ended.writeText(if (soft) SOFT else HARD)
            }
            listeners.forEach { it.signedOut(soft) }
        }
    }

    companion object {
        const val SOFT = "The server asks you to sign in again"
        const val HARD = "The server ended this login"
    }
}
