package dev.polymatheiia.pigeon

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.TextView

private const val WAITING = "waiting"
private const val AWAIT_CLEAR = "await_clear"

/**
 * Logs in to Telegram: the phone number, the code, the two-step password when there is one. What it shows
 * is whatever the [TelegramSession] says it is at; a tap makes one request and the button stays off until
 * the state changes or an error comes back. It never reads the code from SMS or the clipboard: the owner types it.
 */
class TelegramLoginActivity : ThemedActivity() {
    override val secure get() = true

    private val slot get() = intent.getStringExtra(SLOT) ?: NetworkKind.TELEGRAM.id
    private val extra get() = slot != NetworkKind.TELEGRAM.id

    private var source: TelegramSource? = null
    private var session: TelegramSession? = null
    private var state: TgAuthState? = null

    /** The state a request was sent from, until the answer changes the state or comes back as an error. */
    private var waiting: TgAuth? = null

    /** The error that was on the screen when the request went out: it goes away first, and is not the answer. */
    private var awaitClear = false

    /** A refusal the screen makes itself (before any request): the text is not a number. */
    private var localError = ""

    private var restarting = false
    private var unavailable = ""
    private var seen = false

    /** Opened already logged in: stays (to log out) instead of finishing at READY. */
    private var stayAtReady = false
    private var programmatic = false
    private var dialog: AlertDialog? = null
    private var listener: ((TgAuthState) -> Unit)? = null

    private val phone get() = findViewById<EditText>(R.id.tg_phone)
    private val code get() = findViewById<EditText>(R.id.tg_code)
    private val password get() = findViewById<EditText>(R.id.tg_password)
    private val submit get() = findViewById<Button>(R.id.tg_submit)

    override fun onCreate(saved: Bundle?) {
        super.onCreate(saved)
        setContentView(R.layout.telegram_login)
        fitSystemBars(findViewById(android.R.id.content))
        saved?.getString(WAITING)?.let { waiting = TgAuth.valueOf(it) }
        awaitClear = saved?.getBoolean(AWAIT_CLEAR) ?: false

        val edited = object : TextWatcher {
            override fun afterTextChanged(text: Editable) {
                if (programmatic) return
                localError = ""
                render()
            }
            override fun beforeTextChanged(s: CharSequence, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence, start: Int, before: Int, count: Int) {}
        }
        for (field in listOf(phone, code, password)) field.addTextChangedListener(edited)
        submit.setOnClickListener { tapped() }
        findViewById<Button>(R.id.tg_logout).setOnClickListener { confirmLogout() }

        Engine.read(this, { api -> Engine.inbox(api).sources.filterIsInstance<TelegramSource>().firstOrNull { it.network == slot } }) { result ->
            if (isDestroyed) return@read
            val found = result.getOrNull()
            source = found
            if (found == null) {
                unavailable = when {
                    !Telegram.configured -> getString(R.string.thread_telegram_needs_an_api_id)
                    !TdJson.available() -> getString(R.string.thread_tdlib_is_not_built_into)
                    else -> getString(R.string.thread_telegram_is_not_available)
                }
                render()
            } else {
                // Which account this is, when there are several.
                if (found.label != NetworkKind.TELEGRAM.label) {
                    findViewById<TextView>(R.id.tg_title).text = getString(R.string.tg_title_named, found.label)
                }
                attach(found.session)
                // Shown after the session ended: it is replaced, so the login can begin again.
                if (found.session.auth.auth == TgAuth.ENDED) restart()
            }
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putString(WAITING, waiting?.name)
        out.putBoolean(AWAIT_CLEAR, awaitClear)
    }

    override fun onDestroy() {
        dialog?.dismiss()
        detach()
        super.onDestroy()
    }

    private fun attach(next: TelegramSession) {
        detach()
        session = next
        val l: (TgAuthState) -> Unit = { update -> runOnUiThread { if (session === next && !isDestroyed) onState(update) } }
        listener = l
        next.listen(l)
        onState(next.auth)
    }

    private fun detach() {
        listener?.let { session?.unlisten(it) }
        listener = null
    }

    private fun onState(next: TgAuthState) {
        val before = state
        state = next
        val current = waiting
        if (current != null) {
            when {
                next.auth != current -> waiting = null
                next.error.isEmpty() -> awaitClear = false
                // A new error: the answer. The old one on the screen is not.
                !awaitClear -> waiting = null
            }
        }
        if (!seen) {
            seen = true
            stayAtReady = next.auth == TgAuth.READY
        } else if (next.auth != TgAuth.READY) {
            stayAtReady = false
        }
        if (before?.auth != next.auth) {
            localError = ""
            programmatic = true
            code.text.clear()
            password.text.clear()
            if (next.auth == TgAuth.ENDED) phone.text.clear()
            programmatic = false
        }
        // An added account is removed with its log out: there is nothing to log in to again here.
        if (next.gone && extra) {
            if (!isFinishing) finish()
            return
        }
        if (next.auth == TgAuth.READY && !stayAtReady) {
            if (!isFinishing) finish()
            return
        }
        render()
    }

    private fun render() {
        val s = state
        val reason = s?.endedReason.orEmpty()
        val stopped = if (reason.isNotEmpty()) Halts.headline(reason, "Telegram") else ""
        var status = ""
        var field: EditText? = null
        var action = ""
        var enabled = false
        var logout = false
        if (session == null || s == null) {
            status = unavailable
        } else {
            when (s.auth) {
                TgAuth.STARTING -> status = getString(R.string.thread_starting_telegram)
                TgAuth.PHONE -> {
                    status = getString(R.string.thread_enter_your_phone_number_with)
                    field = phone
                    action = getString(R.string.thread_send_code)
                }
                TgAuth.CODE -> {
                    status = if (s.codeLength > 0) getString(R.string.thread_enter_the_digit_code_telegram, s.codeLength) else getString(R.string.thread_enter_the_code_telegram_sent)
                    field = code
                    action = getString(R.string.thread_check_code)
                }
                TgAuth.PASSWORD -> {
                    status = if (s.hint.isNotEmpty()) getString(R.string.thread_password_hint, s.hint) else getString(R.string.thread_enter_your_telegram_password)
                    field = password
                    action = getString(R.string.thread_check_password)
                }
                TgAuth.UNSUPPORTED -> status = s.hint
                TgAuth.READY -> {
                    status = getString(R.string.thread_you_are_logged_in_to)
                    logout = true
                }
                TgAuth.ENDED -> {
                    status = if (reason.isNotEmpty()) "" else getString(R.string.thread_you_are_logged_out_of)
                    action = getString(R.string.thread_log_in_again)
                    enabled = !restarting
                }
            }
            if (field != null) enabled = waiting == null && field.text.isNotBlank()
        }
        if (stopped.isNotEmpty()) status = if (status.isEmpty()) stopped else "$stopped\n$status"
        findViewById<TextView>(R.id.tg_status).apply {
            text = status
            visibility = if (status.isEmpty()) View.GONE else View.VISIBLE
        }
        for (view in listOf(phone, code, password)) view.visibility = if (view === field) View.VISIBLE else View.GONE
        for ((view, label) in listOf(phone to R.id.tg_phone_label, code to R.id.tg_code_label, password to R.id.tg_password_label)) {
            findViewById<View>(label).visibility = view.visibility
        }
        submit.apply {
            text = action
            isEnabled = enabled
            visibility = if (action.isEmpty()) View.GONE else View.VISIBLE
        }
        findViewById<View>(R.id.tg_logout).visibility = if (logout) View.VISIBLE else View.GONE
        val error = localError.ifEmpty { if (waiting != null && awaitClear) "" else s?.error.orEmpty() }
        findViewById<TextView>(R.id.tg_error).apply {
            text = error
            visibility = if (error.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    /** One request per tap: the button is off from here until the state changes or an error arrives. */
    private fun tapped() {
        val s = session ?: return
        val now = state ?: return
        if (waiting != null || !submit.isEnabled) return
        when (now.auth) {
            TgAuth.PHONE -> {
                val typed = phone.text.toString()
                if (!NUMBER.matches(typed.filterNot { it.isWhitespace() || it in "-()." })) {
                    localError = getString(R.string.thread_enter_the_number_with_the)
                    render()
                    return
                }
                wait(now)
                s.submitPhone(typed)
            }
            TgAuth.CODE -> {
                wait(now)
                s.submitCode(code.text.toString())
            }
            TgAuth.PASSWORD -> {
                wait(now)
                s.submitPassword(password.text.toString())
            }
            TgAuth.ENDED -> restart()
            else -> {}
        }
    }

    private fun wait(from: TgAuthState) {
        waiting = from.auth
        awaitClear = from.error.isNotEmpty()
        localError = ""
        render()
    }

    private fun restart() {
        val source = source ?: return
        if (restarting) return
        restarting = true
        render()
        // Opening TDLib again takes its time, and not on this thread.
        Engine.call(this, { source.restart() }) { result ->
            restarting = false
            if (isDestroyed) return@call
            result.onFailure { localError = getString(R.string.thread_telegram_could_not_be_started) }
            attach(source.session)
        }
    }

    private fun confirmLogout() {
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this)
            .setMessage(
                if (extra) getString(R.string.log_out_ask, source?.label.orEmpty()) else getString(R.string.thread_log_out_of_telegram),
            )
            .setNegativeButton(getString(R.string.action_cancel), null)
            .setPositiveButton(getString(R.string.thread_log_out)) { _, _ -> session?.logOut() }
            .showThemed()
    }

    companion object {
        private const val SLOT = "slot"

        fun intent(context: Context, slot: String): Intent = Intent(context, TelegramLoginActivity::class.java).putExtra(SLOT, slot)

        private val NUMBER = Regex("""\+?[0-9]+""")
    }
}
