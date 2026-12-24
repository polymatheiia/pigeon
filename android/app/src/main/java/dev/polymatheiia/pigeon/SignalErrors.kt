package dev.polymatheiia.pigeon

import android.content.Context

/**
 * Why a link of Signal failed, in words. The gomobile boundary keeps only an error's text, so the engine's and
 * Signal's own sentences are what tells them apart.
 */
internal object SignalErrors {
    /** A part of the engine's text, and what the owner is told. The first that fits counts. */
    private val KNOWN = listOf(
        "this is another account" to R.string.signal_error_other_account,
        "previous login step is still running" to R.string.signal_error_busy,
        "scanned in time" to R.string.signal_error_timeout,
        "Login process timed out" to R.string.signal_error_timeout,
        "maximum number of linked devices" to R.string.signal_error_device_limit,
        "rate-limited the linking" to R.string.signal_error_rate_limited,
        "invalid or already used" to R.string.signal_error_code_used,
        "missing a capability" to R.string.signal_error_capability,
        "rejected linking" to R.string.signal_error_rejected,
        "already logged in" to R.string.signal_error_linked,
        // What a phone without a connection gets.
        "dial tcp" to R.string.signal_error_offline,
        "no such host" to R.string.signal_error_offline,
        "network is unreachable" to R.string.signal_error_offline,
        "connection refused" to R.string.signal_error_offline,
        "connection reset" to R.string.signal_error_offline,
        "i/o timeout" to R.string.signal_error_offline,
        "failed to WebSocket dial" to R.string.signal_error_offline,
    )

    private val LIMIT = Regex("""too many pairing attempts: try again later after (\d{1,2}:\d{2})""")

    fun words(context: Context, failed: SignalLinking.Failed): CharSequence {
        val raw = failed.error.message.orEmpty()
        LIMIT.find(raw)?.let { return context.getString(R.string.signal_error_limit, it.groupValues[1]) }
        // A stop says what it is, and what to do about it.
        if (failed.halted != "" && "stopped after an account warning" in raw) return Halts.banner(failed.halted, Accounts.label(NetworkKind.SIGNAL.id))
        val known = KNOWN.firstOrNull { it.first in raw }?.second
        return context.getString(known ?: R.string.signal_error_other)
    }
}
