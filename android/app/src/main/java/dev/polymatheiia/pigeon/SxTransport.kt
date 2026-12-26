package dev.polymatheiia.pigeon

import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One open SimpleX database and the core that works on it, seen from the app. A command blocks until the core answers;
 * events come in order on one thread. Errors are [SxError] and never carry the command, which may hold message text.
 */
interface SxTransport {
    /** Starts handing events (the "result" object of each) to [onEvent]. Called once, before the first command that makes events. */
    fun listen(onEvent: (JSONObject) -> Unit)

    /** The "result" object of the answer. Throws [SxError]. */
    fun send(command: String): JSONObject

    /** Writes an encrypted copy of the plain file at [from] to [to], and returns its cryptoArgs (key and nonce). */
    fun encryptFile(from: String, to: String): JSONObject

    /** Writes the plain content of the encrypted file at [from] to [to]. */
    fun decryptFile(from: String, key: String, nonce: String, to: String)

    fun close()
}

/** The error of what is asked of a restored profile that the owner has not started. Ours, not the core's. */
const val SX_NOT_STARTED = "sxNotStarted"

/** What the core answered with an error. [type] is its own name for it; the message is what the owner reads. */
class SxError(val type: String, val detail: String = "") : Exception(sxWords(type, detail))

/** A database that did not open. Nothing is ever deleted or made anew because of it. */
class SxOpenError(val type: String) : Exception(
    when (type) {
        "errorNotADatabase" -> "The SimpleX database could not be opened with its key."
        "errorMigration" -> "The SimpleX database is from a newer version. Update Pigeon."
        else -> "The SimpleX database could not be opened."
    },
)

/** A sentence for an error of the core. A type that is not known is a refusal; its name is not secret. */
internal fun sxWords(type: String, detail: String): String = when (type) {
    "chatNotStarted" -> "SimpleX is still starting. Try again in a moment."
    "fileNotApproved" -> "This file is on a server you have not approved."
    "BROKER" -> "No connection to the SimpleX server. Check the network and try again."
    "CMD" -> "SimpleX cannot send in this chat now."
    "fileCancelled", "fileNotFound", "fileNotReceived" -> "Unavailable: the file is gone."
    "userContactLinkNotFound" -> "You have no SimpleX address yet."
    "duplicateName", "duplicateLocalDisplayName" -> "That name is already used."
    "chatItemNotFound" -> "That message is gone."
    "invalidChatItemUpdate" -> "That message can no longer be edited."
    "invalidChatItemDelete" -> "That message can no longer be deleted for everyone."
    "noAnswer" -> "SimpleX did not answer."
    SX_NOT_STARTED -> "This restored profile is not started yet. Open Accounts to start using it."
    else -> "SimpleX refused the request."
}

/** The result in an answer or an event of the core, or the [SxError] it says. */
internal fun sxAnswer(text: String): JSONObject {
    val json = runCatching { JSONObject(text) }.getOrNull() ?: throw SxError("noAnswer")
    json.optJSONObject("result")?.let { return it }
    throw sxError(json.optJSONObject("error") ?: throw SxError("noAnswer"))
}

internal fun sxError(error: JSONObject): SxError {
    val outer = error.optString("type")
    // The kind of the failure is one level down, under a name that depends on who failed.
    val inner = sequenceOf("errorType", "agentError", "storeError", "databaseError")
        .firstNotNullOfOrNull { error.optJSONObject(it) }
    val type = inner?.optString("type").orEmpty().ifEmpty { outer }
    // What went wrong in the core's own code is only said here, as a full disk; it is never shown.
    return SxError(type, if (type == "exception") inner?.optString("message").orEmpty() else outer)
}

/** The C calls of one controller, as [SimplexNative] has them. */
interface SxCalls {
    fun command(command: String): String

    /** The next event, or "" when none came in the time it waits. */
    fun receive(): String
    fun encryptFile(from: String, to: String): String
    fun decryptFile(from: String, key: String, nonce: String, to: String): String
    fun closeStore()
}

/** A transport over the C calls: one thread of its own waits for events. */
class CoreTransport(private val calls: SxCalls) : SxTransport {
    private val closed = AtomicBoolean()
    private var thread: Thread? = null

    @Synchronized
    override fun listen(onEvent: (JSONObject) -> Unit) {
        check(thread == null) { "listened to already" }
        thread = Thread({
            while (!closed.get()) {
                try {
                    val text = calls.receive()
                    if (text.isEmpty()) continue
                    // An error that is an event says nothing the app acts on.
                    JSONObject(text).optJSONObject("result")?.let(onEvent)
                } catch (e: Exception) {
                    // A bad event must not stop the ones after it, and is not logged: it may hold message text.
                }
            }
        }, "simplex-receive").apply {
            isDaemon = true
            start()
        }
    }

    override fun send(command: String): JSONObject {
        if (closed.get()) throw SxError("noAnswer")
        return sxAnswer(calls.command(command))
    }

    override fun encryptFile(from: String, to: String): JSONObject {
        val answer = JSONObject(calls.encryptFile(from, to))
        return answer.optJSONObject("cryptoArgs") ?: throw SxError("fileWrite")
    }

    override fun decryptFile(from: String, key: String, nonce: String, to: String) {
        if (calls.decryptFile(from, key, nonce, to).isNotEmpty()) throw SxError("fileNotFound")
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        // The store is closed only once nothing waits on it.
        synchronized(this) { thread }?.takeIf { it !== Thread.currentThread() }?.join()
        calls.closeStore()
    }
}

/** The core of this build. */
object NativeSx {
    private const val WAIT_US = 500_000

    /** Opens the databases at [path] with [key], making them if there are none. Throws [SxOpenError]. */
    fun open(path: String, key: String): SxTransport {
        check(SimplexNative.load()) { "SimpleX is not built into this app" }
        val opened = LongArray(1)
        val said = String(SimplexNative.chatMigrateInit(bytes(path), bytes(key), bytes("yesUp"), opened), Charsets.UTF_8)
        val type = runCatching { JSONObject(said).getString("type") }.getOrDefault("")
        if (type != "ok") throw SxOpenError(type)
        val ctrl = opened[0]
        return CoreTransport(object : SxCalls {
            override fun command(command: String) = String(SimplexNative.chatSendCmd(ctrl, bytes(command)), Charsets.UTF_8)
            override fun receive() = String(SimplexNative.chatRecvMsgWait(ctrl, WAIT_US), Charsets.UTF_8)
            override fun encryptFile(from: String, to: String) =
                String(SimplexNative.chatEncryptFile(ctrl, bytes(from), bytes(to)), Charsets.UTF_8)
            override fun decryptFile(from: String, key: String, nonce: String, to: String) =
                String(SimplexNative.chatDecryptFile(bytes(from), bytes(key), bytes(nonce), bytes(to)), Charsets.UTF_8)
            override fun closeStore() {
                SimplexNative.chatCloseStore(ctrl)
            }
        })
    }

    private fun bytes(text: String) = text.toByteArray(Charsets.UTF_8)
}
