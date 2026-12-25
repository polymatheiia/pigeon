package dev.polymatheiia.pigeon

import dev.polymatheiia.pigeon.mobile.BackupFolder
import dev.polymatheiia.pigeon.mobile.Mobile
import dev.polymatheiia.pigeon.mobile.Session

/** The start of the engine's error when a restore would merge into chats that are there. */
val BackupNeedsConfirm: String get() = Mobile.BackupNeedsConfirm

/** The start of the engine's error for a passphrase that does not open the folder. */
val BackupWrongPassphrase: String get() = Mobile.BackupWrongPassphrase

/** The start of the engine's error for a passphrase that is too easy to guess for a new backup folder. */
val BackupWeakPassphrase: String get() = Mobile.BackupWeakPassphrase

/** What a login needs to end a stop. */
enum class LoginAgain {
    /** A login does not end it: there is another way out, or none here. */
    NO,

    /** Only the login. */
    LOGIN,

    /** The owner looks at the account first. */
    CHECK,
    ;

    companion object {
        /** For a network that stopped with [code] ("" for one that runs). The engine decides; Reconnect ends a [reconnectable] stop. */
        fun after(code: String, reconnectable: Boolean): LoginAgain = when {
            code == "" || reconnectable -> NO
            else -> when (Mobile.logInAgainNeeds(code)) {
                "login" -> LOGIN
                "check" -> CHECK
                else -> NO
            }
        }
    }
}

/** What the owner can do about a stopped network: one thing, so that one button shows. */
enum class WayOut {
    /** It runs. */
    NONE,

    /** The stop says nothing about the account. */
    RECONNECT,
    LOG_IN,

    /** The stored login still stands: the owner looks at the account, and says so. */
    START_AGAIN,
    ;

    companion object {
        fun of(state: SourceState, network: String): WayOut = when {
            state.stopped == "" -> NONE
            state.reconnectable -> RECONNECT
            // Its session is its library's, TDLib's or Matrix's: only a login brings it back.
            Accounts.kindOf(network) == NetworkKind.TELEGRAM || Accounts.kindOf(network) == NetworkKind.MATRIX || LoginAgain.after(state.stopped, false) != LoginAgain.NO -> LOG_IN
            else -> START_AGAIN
        }
    }
}

/**
 * The engine's errors the app tells apart by more than a message. The gomobile boundary keeps only an error's text, so
 * the engine leads the text of each with a code; this is the one place that reads it.
 */
enum class EngineFault(val code: String) {
    /** Too many sends in a minute: a notice to wait, not a failure. */
    SEND_RATE(Mobile.ErrCodeSendRate),

    /** A picture was not asked for because of the pace: it may be asked again. */
    PICTURE_RATE(Mobile.ErrCodePictureRate),
    ;

    companion object {
        /** The engine could not ask the network now (still connecting, or stopped after an account warning): a wait, not a verdict. */
        fun notReady(error: Throwable?): Boolean {
            val text = error?.message ?: return false
            return "still connecting" in text || "stopped after an account warning" in text
        }

        /** The cookies were of another account. The engine kept them from the network and still waits for the right ones. */
        fun otherAccount(error: Throwable?): Boolean = "this is another account" in (error?.message ?: "")

        fun of(error: Throwable?): EngineFault? {
            val text = error?.message ?: return null
            return entries.firstOrNull { it.code in text }
        }
    }
}
