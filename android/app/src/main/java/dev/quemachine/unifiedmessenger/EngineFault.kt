package dev.quemachine.unifiedmessenger

import dev.quemachine.unifiedmessenger.mobile.BackupFolder
import dev.quemachine.unifiedmessenger.mobile.Mobile
import dev.quemachine.unifiedmessenger.mobile.Session

/** The start of the engine's error when a restore would merge into chats that are there. */
val BackupNeedsConfirm: String get() = Mobile.BackupNeedsConfirm

/** The start of the engine's error for a passphrase that does not open the folder. */
val BackupWrongPassphrase: String get() = Mobile.BackupWrongPassphrase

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

        fun of(error: Throwable?): EngineFault? {
            val text = error?.message ?: return null
            return entries.firstOrNull { it.code in text }
        }
    }
}
