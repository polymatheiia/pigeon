package dev.polymatheiia.pigeon

import android.os.Build
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

enum class TgAuth { STARTING, PHONE, CODE, PASSWORD, UNSUPPORTED, READY, ENDED }

/**
 * Where the login stands. [hint] is the two-step password's hint, or what to do for UNSUPPORTED;
 * [error] is the last refusal, in words that never repeat what was typed; [endedReason] is why Telegram
 * stopped, while it has.
 */
data class TgAuthState(
    val auth: TgAuth,
    val hint: String = "",
    val codeLength: Int = 0,
    val error: String = "",
    val endedReason: String = "",
    /** The owner's own log out has finished: there is nothing left of this login. */
    val gone: Boolean = false,
)

/**
 * One TDLib client and the login it goes through. Updates and answers are taken off TDLib's thread at
 * once and handled in order on this session's own thread, so nothing here can hold up TDLib. [auth] is
 * a snapshot that may be read from anywhere; listeners are called on the session's thread. A session
 * that has ended or closed is not reused: logging in again is a new [TelegramSession].
 */
class TelegramSession(
    val dir: File,
    private val key: ByteArray,
    open: () -> TdTransport,
    private val apiId: Int,
    private val apiHash: String,
    private val emit: (String) -> Unit,
) {
    /** The slot of the account: its directory is named after it, see [Accounts]. */
    val network: String = dir.name.takeIf { Accounts.kindOf(it) == NetworkKind.TELEGRAM } ?: NetworkKind.TELEGRAM.id

    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "telegram-session").apply { isDaemon = true } }
    private val listeners = CopyOnWriteArrayList<(TgAuthState) -> Unit>()
    private val updateListeners = CopyOnWriteArrayList<(JSONObject) -> Unit>()
    private val closed = AtomicBoolean()

    /** A barrier for tests: returns when what the session's thread was given before the call has been handled. */
    internal fun idle() {
        runCatching { worker.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS) }
    }

    // Only touched on the worker thread.
    private var parametersSent = false
    private var wasReady = false
    private var finished = false
    @Volatile private var ownLogout = false

    val td: TdClient = TdClient(open())

    @Volatile var auth: TgAuthState = TgAuthState(TgAuth.STARTING, endedReason = stoppedReason())
        private set

    @Volatile var myID: Long = 0L

    /** The account's own name, once Telegram has told it. */
    @Volatile var myName: String = ""
        private set

    /** Told when [myName] becomes known. */
    @Volatile var onNamed: () -> Unit = {}

    val isClosed: Boolean get() = closed.get()

    init {
        dir.mkdirs()
        td.onUpdate = { update -> post { handle(update) } }
        td.transport.start()
    }

    fun listen(l: (TgAuthState) -> Unit) {
        listeners.add(l)
    }

    fun unlisten(l: (TgAuthState) -> Unit) {
        listeners.remove(l)
    }

    /**
     * Calls [l] with every update that is not about authorization, in order, on the session's thread. It must
     * not wait for an answer from TDLib (that would stop the thread that delivers answers' follow-ups): a
     * listener that needs a call hands it to a thread of its own.
     */
    fun onUpdate(l: (JSONObject) -> Unit) {
        updateListeners.add(l)
    }

    fun offUpdate(l: (JSONObject) -> Unit) {
        updateListeners.remove(l)
    }

    /** Why Telegram stopped, until the next login completes. "" while running or when it never ran. */
    fun stoppedReason(): String =
        try {
            marker.takeIf { it.isFile }?.readText()?.trim().orEmpty()
        } catch (e: Exception) {
            ""
        }

    fun submitPhone(number: String) = post {
        if (!accepting(TgAuth.PHONE)) return@post
        val cleaned = number.filterNot { it.isWhitespace() || it in "-()." }
        if (!PHONE.matches(cleaned)) {
            fail("Enter the number with the country code")
            return@post
        }
        val settings = obj(
            "phoneNumberAuthenticationSettings",
            "allow_flash_call" to false,
            "allow_missed_call" to false,
            "is_current_phone_number" to false,
            "has_unknown_phone_number" to false,
            "allow_sms_retriever_api" to false,
        )
        ask(obj("setAuthenticationPhoneNumber", "phone_number" to cleaned, "settings" to settings))
    }

    fun submitCode(code: String) = post {
        if (!accepting(TgAuth.CODE)) return@post
        val cleaned = code.filterNot { it.isWhitespace() || it == '-' }
        if (cleaned.isEmpty()) {
            fail("Enter the code")
            return@post
        }
        ask(obj("checkAuthenticationCode", "code" to cleaned))
    }

    fun submitPassword(password: String) = post {
        if (!accepting(TgAuth.PASSWORD)) return@post
        if (password.isEmpty()) {
            fail("Enter the password")
            return@post
        }
        ask(obj("checkAuthenticationPassword", "password" to password))
    }

    /** The owner's own logout: it is not Telegram ending the session, so nothing is left to say so. */
    fun logOut() = post {
        if (finished) return@post
        ownLogout = true
        marker.delete()
        // On disk: the app may stop before Telegram has confirmed, and the log out then ends at a later start.
        runCatching { leaving.createNewFile() }
        request(obj("logOut"), failed = { ownLogout = false; leaving.delete() })
    }

    fun close() {
        // The owner closing is not the session ending.
        ownLogout = true
        shutDown()
    }

    private val marker: File get() = File(dir, "ended")
    private val leaving: File get() = File(dir, "leaving")

    private fun gone() = change(auth.copy(gone = true))

    private fun post(task: () -> Unit) {
        try {
            worker.execute {
                try {
                    task()
                } catch (e: Exception) {
                    // Nothing is logged: what failed may hold what was typed.
                }
            }
        } catch (e: RejectedExecutionException) {
            // Closed.
        }
    }

    private fun shutDown() {
        if (!closed.compareAndSet(false, true)) return
        td.close()
        worker.shutdown()
    }

    private fun accepting(state: TgAuth) = !finished && !closed.get() && auth.auth == state

    private fun handle(update: JSONObject) {
        if (update.optString("@type") != "updateAuthorizationState") {
            for (l in updateListeners) {
                try {
                    l(update)
                } catch (e: Exception) {
                    // A listener's failure is its own.
                }
            }
            return
        }
        val state = update.optJSONObject("authorization_state") ?: return
        val type = state.optString("@type")
        if (finished) {
            // Whatever TDLib goes on to say after the end (a phone number again, say) is not a login.
            if (type == "authorizationStateClosed") {
                shutDown()
                if (leaving.exists()) gone()
            }
            return
        }
        when (type) {
            "authorizationStateWaitTdlibParameters" -> sendParameters()
            "authorizationStateWaitPhoneNumber" -> {
                set(TgAuth.PHONE)
                // Asked for a number although a log out was under way: it finished while nobody listened.
                if (leaving.exists()) gone()
            }
            "authorizationStateWaitCode" -> {
                val codeType = state.optJSONObject("code_info")?.optJSONObject("type")
                set(TgAuth.CODE, codeLength = codeType?.optInt("length", 0) ?: 0)
            }
            "authorizationStateWaitPassword" -> set(TgAuth.PASSWORD, hint = state.optString("password_hint"))
            "authorizationStateWaitEmailAddress",
            "authorizationStateWaitEmailCode",
            "authorizationStateWaitRegistration",
            "authorizationStateWaitPremiumPurchase",
            "authorizationStateWaitOtherDeviceConfirmation",
            -> set(TgAuth.UNSUPPORTED, hint = UNSUPPORTED_HINT)
            "authorizationStateReady" -> ready()
            "authorizationStateLoggingOut", "authorizationStateClosing", "authorizationStateClosed" -> {
                finished = true
                if (wasReady && !ownLogout) {
                    end(if (type == "authorizationStateLoggingOut") ENDED_BY_TELEGRAM else LOGGED_OUT)
                } else {
                    marker.delete()
                    set(TgAuth.ENDED)
                }
                if (type == "authorizationStateClosed") {
                    shutDown()
                    if (leaving.exists()) gone()
                }
            }
        }
    }

    private fun sendParameters() {
        // TDLib may ask again; the parameters go once per client.
        if (parametersSent) return
        parametersSent = true
        val parameters = obj(
            "setTdlibParameters",
            "use_test_dc" to false,
            "database_directory" to File(dir, "db").path,
            "files_directory" to File(dir, "files").path,
            "database_encryption_key" to Base64.encodeToString(key, Base64.NO_WRAP),
            "use_file_database" to true,
            "use_chat_info_database" to true,
            "use_message_database" to true,
            "use_secret_chats" to false,
            "api_id" to apiId,
            "api_hash" to apiHash,
            "system_language_code" to "en",
            "device_model" to Build.MODEL,
            "system_version" to Build.VERSION.RELEASE,
            "application_version" to BuildConfig.VERSION_NAME,
        )
        request(parameters, failed = { fail(it) }) {
            td.send(obj("setOption", "name" to "online", "value" to obj("optionValueBoolean", "value" to false)))
            td.send(obj("setLogVerbosityLevel", "new_verbosity_level" to 0))
            // TDLib's own downloading is off on every network: files come when the app asks.
            for (network in listOf("networkTypeMobile", "networkTypeMobileRoaming", "networkTypeWiFi", "networkTypeOther")) {
                val settings = obj(
                    "autoDownloadSettings",
                    "is_auto_download_enabled" to false,
                    "max_photo_file_size" to 0,
                    "max_video_file_size" to 0,
                    "max_other_file_size" to 0,
                    "video_upload_bitrate" to 0,
                    "preload_large_videos" to false,
                    "preload_next_audio" to false,
                    "preload_stories" to false,
                    "use_less_data_for_calls" to false,
                )
                td.send(obj("setAutoDownloadSettings", "settings" to settings, "type" to obj(network)))
            }
        }
    }

    private fun ready() {
        wasReady = true
        val hadReason = stoppedReason().isNotEmpty()
        marker.delete()
        leaving.delete()
        set(TgAuth.READY)
        if (hadReason) emitState()
        request(obj("getMe")) { answer ->
            myID = answer.optLong("id")
            myName = listOf(answer.optString("first_name"), answer.optString("last_name")).filter { it.isNotBlank() }.joinToString(" ")
            if (myName.isNotEmpty()) runCatching { onNamed() }
        }
    }

    /** Telegram ended the session. The reason is kept until the next login completes. */
    private fun end(reason: String) {
        val before = stoppedReason()
        try {
            dir.mkdirs()
            marker.writeText(reason)
        } catch (e: Exception) {
            // The state still says so for this run.
        }
        set(TgAuth.ENDED, endedReason = reason)
        if (before != reason) emitState()
    }

    private fun set(
        state: TgAuth,
        hint: String = "",
        codeLength: Int = 0,
        endedReason: String = if (state == TgAuth.READY) "" else stoppedReason(),
    ) {
        change(TgAuthState(state, hint, codeLength, "", endedReason))
    }

    private fun fail(message: String) = change(auth.copy(error = message))

    private fun change(next: TgAuthState) {
        if (next == auth) return
        auth = next
        for (l in listeners) {
            try {
                l(next)
            } catch (e: Exception) {
                // A listener's failure is its own.
            }
        }
    }

    private fun emitState() {
        val event = JSONObject()
            .put("type", "state")
            .put("network", network)
            .put("chatID", "")
            .put("messageID", "")
            .put("notify", false)
            .put("status", auth.auth.name.lowercase())
        try {
            emit(event.toString())
        } catch (e: Exception) {
            // The source's own failure.
        }
    }

    /** One login step. A refusal changes only the error, and nothing is sent again. */
    private fun ask(body: JSONObject) {
        change(auth.copy(error = ""))
        request(body, failed = { fail(it) })
    }

    /** Sends [request]; the answer is handled on the session's thread. */
    private fun request(request: JSONObject, failed: ((String) -> Unit)? = null, answered: (JSONObject) -> Unit = {}) {
        val refused = { message: String -> failed?.invoke(message); Unit }
        try {
            td.transport.send(request) { answer ->
                post {
                    if (answer.optString("@type") == "error") {
                        refused(describe(answer.optInt("code"), answer.optString("message")))
                    } else {
                        answered(answer)
                    }
                }
            }
        } catch (e: Exception) {
            refused("Telegram did not answer")
        }
    }

    /** What to tell the owner for a TDLib error, without repeating anything that was sent. */
    private fun describe(code: Int, message: String): String {
        val wait = FLOOD.find(message)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }
        if (wait != null) return "Too many attempts, retry after $wait s"
        if (code == 420 || code == 429) return "Too many attempts, try again later"
        return when {
            message.startsWith("PHONE_CODE_INVALID") || message.startsWith("PHONE_CODE_EMPTY") -> "That code is not right"
            message.startsWith("PHONE_CODE_EXPIRED") -> "That code has expired, ask for a new one"
            message.startsWith("PASSWORD_HASH_INVALID") -> "That password is not right"
            message.startsWith("PHONE_NUMBER_INVALID") -> "Telegram does not accept that number"
            message.startsWith("PHONE_NUMBER_BANNED") -> "Telegram has banned that number"
            CODE_NAME.matches(message) -> "Telegram refused it: " + message.lowercase().replace('_', ' ')
            else -> "Telegram refused the request"
        }
    }

    private companion object {
        val PHONE = Regex("""\+?[0-9]+""")
        val FLOOD = Regex("""FLOOD_WAIT_(\d+)|retry after (\d+)""", RegexOption.IGNORE_CASE)
        val CODE_NAME = Regex("""[A-Z][A-Z0-9_]{2,60}""")
        const val UNSUPPORTED_HINT = "Sign up or confirm in the official Telegram app first"
        const val ENDED_BY_TELEGRAM = "Telegram ended the session"
        const val LOGGED_OUT = "Telegram logged this app out"
    }
}
