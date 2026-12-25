package dev.polymatheiia.pigeon

import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan

/**
 * What a stopped network or a failed call says to the owner: a sentence about what happened and what to do next, and
 * the engine's own word for it on a smaller second line, for whoever has to look it up.
 */
object Halts {
    /** A Matrix account whose kept login could not be gone on with. */
    const val MATRIX_UNREACHED = "matrix-unreached"

    /** What a network that stopped with [code] means, and the step the owner can take. */
    fun headline(code: String, label: String): String = when (code) {
        "checkpoint", "challenge" ->
            "$label wants you to confirm it is you. Open $label, confirm it, then log in again here. Nothing more is sent until then."
        "consent" ->
            "$label wants you to accept new terms. Open $label, accept them, then log in again here. Nothing more is sent until then."
        "suspended" -> "$label suspended the account. Nothing more is sent. Check the account on $label, then start again in Accounts."
        "logged-out" -> "$label logged this phone out. Log in again to continue. Nothing more is sent until then."
        "rate-limited" -> "$label is slowing the connection down. Nothing more is sent. Wait a while, then start again in Accounts."
        "send-rejected" -> "$label refused a message. Nothing more is sent. Check the account on $label, then start again in Accounts."
        "wa-logged-out", "wa-main-device-gone", "wa-unknown-logout", "wa-not-logged-in" ->
            "$label unlinked this phone. Link it again to continue. Nothing more is sent until then."
        "wa-temporary-ban" -> "$label is banned for a while. Nothing more is sent. Open WhatsApp to see for how long, then start again in Accounts."
        MATRIX_UNREACHED -> "$label could not reach its server. Nothing arrives until it does. It tries again by itself, or tap Reconnect."
        "signal-logged-out", "signal-not-logged-in" ->
            "$label unlinked this phone. Link it again to continue. Nothing more is sent until then."
        "signal-rate-limited" -> "$label is slowing this phone down. Nothing more is sent. Wait a while, then start again in Accounts."
        "signal-connection-failed" -> "The connection to $label failed. Nothing is wrong with the account. Tap Reconnect."
        "client-outdated", "wa-client-outdated" -> "$label no longer accepts this version of Pigeon. Nothing more is sent. Update Pigeon, then start again in Accounts."
        "Telegram ended the session" -> "Telegram ended this phone's session. Log in again to continue. Nothing more is sent until then."
        MatrixSession.SOFT -> "$label asks this phone to sign in again. Log in again to continue. Nothing more is sent until then."
        MatrixSession.HARD -> "$label ended this phone's login. Log in again to continue. Nothing more is sent until then."
        SX_ANOTHER_CLIENT -> "$label is also running on another device, which took its connections. Stop it there, then start again in Accounts."
        SX_NEWER -> "$label's database is from a newer version. Nothing was deleted. Update Pigeon."
        SX_OPEN -> "$label's database could not be opened. Nothing was deleted."
        SX_START -> "$label could not start. Start it again in Accounts."
        else -> "$label stopped. Nothing more is sent. See Accounts, or open Log for details."
    }

    /** The banner of a stopped network: the sentence, then, only for a code the sentence does not explain, the code in small type. */
    fun banner(code: String, label: String): CharSequence =
        if (code in EXPLAINED) headline(code, label) else withDetails(headline(code, label), code)

    private val EXPLAINED = setOf(
        "checkpoint", "challenge", "consent", "suspended", "logged-out", "rate-limited", "send-rejected", "Telegram ended the session",
        "wa-logged-out", "wa-main-device-gone", "wa-unknown-logout", "wa-not-logged-in", "wa-temporary-ban", "wa-client-outdated",
        MATRIX_UNREACHED, MatrixSession.SOFT, MatrixSession.HARD,
        SX_ANOTHER_CLIENT, SX_NEWER, SX_OPEN, SX_START,
        "signal-logged-out", "signal-not-logged-in", "signal-rate-limited", "signal-connection-failed", "client-outdated",
    )

    /** The text of a failed call: a known failure in words, an unknown one as a generic sentence, the original on a second line. */
    fun error(error: Throwable): CharSequence {
        val raw = (error.message ?: error.toString()).trim()
        // A short notice, not a failure: the engine only asks for a pause, and the text stays in the box.
        if (EngineFault.of(error) == EngineFault.SEND_RATE) return "Sending too fast. Wait a moment, then send again."
        // The engine's pacing of searches and number lookups: its sentence names the time, so it is shown as it is.
        PACING.find(raw)?.let { return it.value }
        val known = when {
            "stopped after an account warning" in raw -> "This network stopped after an account warning. Check the account, then log in again."
            "stopped, tap Reconnect" in raw -> "The connection stopped. Tap Reconnect."
            "still connecting" in raw -> "Still connecting. Try again in a moment."
            // Signal's history, asked for before the phone handed it over.
            "still coming from your phone" in raw ->
                return "Older messages are still coming from your phone. Try again later. If Accounts says they did not come, try again there."
            error is java.net.UnknownHostException || error is java.net.SocketTimeoutException ->
                "No connection. Check the network and try again."
            else -> null
        }
        if (known != null) return withDetails(known, raw)
        // A sentence the app wrote itself is shown as it is; a class name or an engine's error chain is not for the owner.
        if (looksHuman(raw)) return raw
        return withDetails("Something went wrong. Try again, or open Log for details.", raw)
    }

    private val PACING = Regex("too many (searches|number lookups)[^\\n]*")

    private fun looksHuman(raw: String): Boolean =
        raw.isNotBlank() && raw.length <= 160 && !raw.contains('\n') &&
            listOf("Exception", "java.", "kotlin.", "android.", "context deadline", "rpc error", "EOF").none { it in raw } &&
            raw.split(": ").size <= 2

    private fun withDetails(sentence: String, details: String): CharSequence {
        if (details.isBlank()) return sentence
        val text = "Details: ${details.take(300)}"
        return SpannableStringBuilder(sentence).append('\n').append(text).apply {
            setSpan(RelativeSizeSpan(0.85f), length - text.length, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }
}
