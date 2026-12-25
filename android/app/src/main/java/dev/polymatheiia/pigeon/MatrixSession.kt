package dev.polymatheiia.pigeon

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * What a log out of this phone would take with it. [onlyDevice]: no other verified device of the owner is left.
 * [backup]: keys go to the server's key backup. [uploaded]: every one of them got there.
 */
data class MatrixLogoutRisk(
    val checked: Boolean = false,
    val onlyDevice: Boolean = false,
    val backup: Boolean = false,
    val uploaded: Boolean = false,
    /** The server only asks to sign in again: that would keep everything. */
    val signedOut: Boolean = false,
) {
    /** Some messages may not be readable again. */
    val lossy get() = !checked || (backup && !uploaded) || (!backup && onlyDevice)

    /** Waiting longer may help. */
    val waitable get() = checked && backup && !uploaded

    /** What to say beside the question, if anything. */
    val loss: Int?
        get() = when {
            signedOut -> R.string.matrix_log_out_signed_out
            !checked -> R.string.matrix_log_out_unchecked
            waitable -> R.string.matrix_log_out_not_uploaded
            !backup -> if (onlyDevice) R.string.matrix_log_out_only_device else R.string.matrix_log_out_backup_off
            onlyDevice -> R.string.matrix_log_out_recovery_needed
            else -> null
        }
}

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
     * The login the server asks to have again: the same user and device, on the stores that are there. Null for an
     * account that is new, runs, or was ended for good.
     */
    fun softLogin(): MatrixSaved? = if (saved.isFile && stoppedReason() == SOFT) read() else null

    /**
     * A client for a server the owner is about to sign in to. Stores of an earlier login are of no use to a new device
     * and are wiped first; after a soft logout they are the device's own, and [server] is the one it was on.
     */
    @Synchronized
    fun begin(server: String): MatrixGateway {
        // A kept login that was not gone on with yet would be wiped too.
        check(!kept || stoppedReason().isNotEmpty()) { "This account is signed in" }
        abandon()
        gateway?.close()
        gateway = null
        val again = softLogin()
        if (again == null) wipe()
        dir.mkdirs()
        return open(again?.homeserver ?: server).also {
            again?.let(it::signInAs)
            it.listener = relay
            pending = it
        }
    }

    private var pending: MatrixGateway? = null

    /** What the server of [made] offers. One that is not reached over HTTPS is refused before anything is sent. */
    fun probe(made: MatrixGateway): MatrixServer = made.probe().also { check(isSafe(it.url)) { notSafe() } }

    private fun notSafe() = context.getString(R.string.matrix_not_https)

    /** The login on [made] went through: it is saved and the sync starts. */
    @Synchronized
    fun finish(made: MatrixGateway) {
        check(made === pending) { "That sign-in was given up" }
        val login = made.saved()
        // A server may name another address as it takes a login. Nothing more goes there, not even a logout.
        if (!isSafe(login.homeserver)) {
            abandon()
            error(notSafe())
        }
        val before = softLogin()
        if (before != null && login.userID != before.userID) {
            // The server made it, so the server is told to end it.
            runCatching { made.logout() }
            abandon()
            error(otherUser(before))
        }
        write(login)
        ended.delete()
        pending = null
        gateway = made
        try {
            made.start()
        } catch (e: Exception) {
            // The login is good and saved, so the owner is not told to sign in once more: it is gone on with, as
            // after a restart. A client left here would look healthy and never sync.
            gateway = null
            runCatching { made.close() }
        }
        listeners.forEach { it.signedIn() }
    }

    /** Refuses a name that is not the one of the kept login. */
    fun checkUser(typed: String) {
        val before = softLogin() ?: return
        val name = if (typed.startsWith("@")) before.userID else before.userID.removePrefix("@").substringBefore(':')
        check(typed.equals(name, ignoreCase = true)) { otherUser(before) }
    }

    private fun otherUser(before: MatrixSaved) = context.getString(R.string.matrix_other_user, before.userID)

    /** Runs the sign-in of [made] and finishes it. */
    fun signIn(made: MatrixGateway, login: () -> Unit) {
        try {
            login()
        } catch (e: Exception) {
            // The SDK refuses by itself to mix two users in one store.
            val before = softLogin()
            if (before != null && "match the account" in e.message.orEmpty()) throw IllegalStateException(otherUser(before), e)
            throw e
        }
        finish(made)
    }

    /** Gives up a sign-in that was not finished. */
    @Synchronized
    fun abandon() {
        runCatching { pending?.close() }
        pending = null
    }

    /**
     * Looks at what a log out would lose, and waits up to [limitMS] for the key backup to have every key. It holds no
     * lock while it waits, so the owner can log out meanwhile. Not for the main thread.
     */
    fun logoutRisk(limitMS: Long): MatrixLogoutRisk {
        runCatching { resume() }
        val made = gateway?.takeIf { loggedIn } ?: return MatrixLogoutRisk(signedOut = stoppedReason() == SOFT)
        val trust = runCatching { made.trust() }.getOrNull()
        if (trust == null || trust.recovery == MatrixTrust.Recovery.UNKNOWN) return MatrixLogoutRisk()
        val backup = trust.recovery == MatrixTrust.Recovery.ON
        val uploaded = backup && runCatching { made.uploadKeys(limitMS) }.getOrDefault(false)
        return MatrixLogoutRisk(checked = true, onlyDevice = !trust.otherDevices, backup = backup, uploaded = uploaded)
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

    /** Closes the client of the kept login, which [resume] makes anew. A sign-in under way goes on. */
    @Synchronized
    fun drop() {
        runCatching { gateway?.close() }
        gateway = null
    }

    @Synchronized
    fun close() {
        abandon()
        runCatching { gateway?.close() }
        gateway = null
    }

    private fun wipe() {
        val names = listOf("session" + Vault.SUFFIX, "ended", "notices" + Vault.SUFFIX, "data", "cache", "media", "plain")
        for (name in names) File(dir, name).deleteRecursively()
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
            // Before a sign-in is finished [finish] writes it, once it is known whose it is.
            if (pending == null && this@MatrixSession.saved.isFile) write(saved)
        }

        override fun signedOut(soft: Boolean) {
            runCatching {
                dir.mkdirs()
                ended.writeText(if (soft) SOFT else HARD)
            }
            // Left running, the SDK goes on asking with a login that is over. It is the SDK that is calling, so it is
            // closed from another thread: from this one it would wait for itself.
            gateway?.let { over ->
                thread(name = "matrix-signed-out") {
                    synchronized(this@MatrixSession) { if (gateway === over) drop() }
                }
            }
            listeners.forEach { it.signedOut(soft) }
        }
    }

    companion object {
        /**
         * A password and tokens go over this, and the SDK does not follow Android's rule against plain HTTP. A debug
         * build also reaches a throwaway server on this computer.
         */
        fun isSafe(url: String): Boolean {
            val address = runCatching { java.net.URI(url) }.getOrNull() ?: return false
            return address.scheme.equals("https", ignoreCase = true) ||
                (BuildConfig.DEBUG && address.host in listOf("127.0.0.1", "10.0.2.2"))
        }

        const val SOFT = "The server asks you to sign in again"
        const val HARD = "The server ended this login"
    }
}
