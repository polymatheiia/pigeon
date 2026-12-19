package dev.quemachine.unifiedmessenger

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Process
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.IOException
import java.security.SecureRandom
import java.util.Timer
import kotlin.concurrent.schedule
import kotlin.concurrent.thread

private const val MAX_BYTES = 8192
private const val READ_TIMEOUT_MS = 10_000
private const val NOTHING_CAME = "Nothing came from the computer."
private const val NOT_UNDERSTOOD = "The computer's message was not understood."

/** adb's shell, or root. */
fun isAdb(uid: Int): Boolean = uid == Process.SHELL_UID || uid == Process.ROOT_UID

/**
 * Waits for one message from scripts/send-login.py: the login's cookies as a JSON
 * object, on an abstract socket named after [code]. Nothing of a message is put
 * into a reply, an error or a log.
 */
class ComputerLogin(
    private val required: List<String>,
    private val allowed: (Int) -> Boolean = ::isAdb,
    private val timeoutMS: Long = 120_000,
    /** Once, off the main thread, never after [close]. It must not block. */
    private val done: (Result<Map<String, String>>) -> Unit,
) : AutoCloseable {
    /** Another app cannot claim the socket's name first without knowing it. */
    val code: String = SecureRandom().nextInt(1_000_000).toString().padStart(6, '0')

    private var server: LocalServerSocket? = null
    private var ended = false
    /** Made by [start]: a login that is never started has no thread to leave behind. */
    private var timer: Timer? = null

    @Synchronized
    fun start() {
        val listening = LocalServerSocket("um-login-$code")
        server = listening
        timer = Timer("um-login", true)
        timer!!.schedule(timeoutMS) {
            synchronized(this@ComputerLogin) {
                if (server == null) return@synchronized
                stopListening()
                end(Result.failure(IOException(NOTHING_CAME)))
            }
        }
        thread(isDaemon = true) { accept(listening) }
    }

    @Synchronized
    override fun close() {
        ended = true
        stopListening()
    }

    private fun accept(listening: LocalServerSocket) {
        while (true) {
            val peer = try {
                listening.accept()
            } catch (e: IOException) {
                return
            }
            // The first allowed peer ends listening, whatever it sends.
            val taken = synchronized(this) {
                val ours = server != null && runCatching { allowed(peer.peerCredentials.uid) }.getOrDefault(false)
                if (ours) stopListening()
                ours
            }
            peer.use { if (taken) receive(it) }
            if (taken) return
        }
    }

    @Synchronized
    private fun stopListening() {
        val listening = server ?: return
        server = null
        timer?.cancel()
        // close() alone does not wake accept().
        runCatching { Os.shutdown(listening.fileDescriptor, OsConstants.SHUT_RDWR) }
        runCatching { listening.close() }
    }

    private fun receive(peer: LocalSocket) {
        val message = runCatching {
            peer.soTimeout = READ_TIMEOUT_MS
            parse(readLine(peer))
        }
        synchronized(this) {
            val reply = when {
                ended -> "error: the phone stopped listening"
                message.isSuccess -> "ok"
                else -> "error: not the expected message"
            }
            runCatching { peer.outputStream.write("$reply\n".toByteArray()) }
            // A new exception: a parser's message repeats what it could not parse.
            end(message.fold({ Result.success(it) }, { Result.failure(IOException(NOT_UNDERSTOOD)) }))
        }
    }

    private fun readLine(peer: LocalSocket): String {
        val buffer = ByteArray(MAX_BYTES + 1)
        var length = 0
        while (length < buffer.size) {
            val read = peer.inputStream.read(buffer, length, buffer.size - length)
            if (read < 0) break
            for (i in length until length + read) {
                if (buffer[i] == '\n'.code.toByte()) return String(buffer, 0, i)
            }
            length += read
        }
        throw IOException("no line")
    }

    private fun parse(line: String): Map<String, String> {
        val json = JSONObject(line)
        val message = json.keys().asSequence().associateWith { json.get(it) as String }
        require(required.all { !message[it].isNullOrEmpty() })
        return message
    }

    @Synchronized
    private fun end(result: Result<Map<String, String>>) {
        if (ended) return
        ended = true
        done(result)
    }
}
