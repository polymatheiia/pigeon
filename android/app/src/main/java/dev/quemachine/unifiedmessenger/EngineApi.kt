package dev.quemachine.unifiedmessenger

import dev.quemachine.unifiedmessenger.mobile.BackupFolder
import dev.quemachine.unifiedmessenger.mobile.Mobile
import dev.quemachine.unifiedmessenger.mobile.Session

/**
 * The engine as the screens use it: a copy of the Go binding, so that tests can
 * put a fake behind it. Calls block; none belongs on the main thread.
 */
interface EngineApi {
    fun startLogin(flowID: String): String
    fun submitCookies(payload: String, userAgent: String): String
    fun submitInput(payload: String): String

    /** Waits for the code a display_and_wait step shows to be entered on the phone; returns the next step. */
    fun waitLogin(): String

    /** The account's phone number as "+digits", or "" when there is none. */
    fun accountName(): String
    fun loggedIn(): Boolean
    fun historySetUp(): Boolean
    fun chats(): String
    fun messages(chatID: String, beforeMS: Long, beforeID: String): String
    fun send(chatID: String, text: String): String
    fun markRead(chatID: String)

    /**
     * Returns once the file is copied and the message queued, pending; the upload runs after that.
     * The three numbers are 0 where the app does not know them.
     */
    fun sendFile(chatID: String, path: String, kind: String, mime: String, name: String, width: Long, height: Long, durationMS: Long): String
    fun retry(messageID: String): String

    /** The path of the message's file, downloaded first unless it is cached. */
    fun fetch(messageID: String): String
    fun cancel(messageID: String)

    /** Notes that the files of these messages (a JSON array of IDs) were just seen. */
    fun touch(messageIDs: String)

    /** The people found, as JSON. */
    fun search(query: String): String
    fun startChat(personID: String): String

    /** personIDs is a JSON array. */
    fun createGroup(name: String, personIDs: String): String

    /** True means there is nothing older. */
    fun loadOlder(chatID: String): Boolean

    /** Why the engine stopped, or "" if it did not. */
    fun halted(): String
    fun acceptRequest(chatID: String)
    fun deleteRequest(chatID: String)

    /** True after a stop that says nothing about the account. */
    fun reconnectable(): Boolean
    fun reconnect()

    /** When the engine will connect, in unix milliseconds, or 0. */
    fun waitingUntil(): Long

    /** Records that a chat of a network the engine does not run (Telegram) is a person here. Groups have none. */
    fun linkChat(network: String, chatID: String, isGroup: Boolean) {}
    fun unlinkChat(network: String, chatID: String) {}

    /**
     * Makes the folder a backup folder, or checks the passphrase against one that is, and returns the key to keep.
     * The calls of a network that has no backup fail.
     */
    fun backupSetup(folder: BackupFolder, passphrase: String): ByteArray = throw UnsupportedOperationException()

    /** One backup run. extra is a JSON object of strings; scope names this engine in the folder. Returns JSON. */
    fun backupRun(folder: BackupFolder, key: ByteArray, extra: String, scope: String): String =
        throw UnsupportedOperationException()

    /** Adds the backup to what is here; with chats here it fails with [BackupNeedsConfirm] unless confirmed. Returns JSON. */
    fun backupRestore(folder: BackupFolder, passphrase: String, scope: String, confirm: Boolean): String =
        throw UnsupportedOperationException()

    fun close()
}

class RealEngine(private val session: Session) : EngineApi {
    override fun startLogin(flowID: String): String = session.startLogin(flowID)
    override fun submitCookies(payload: String, userAgent: String): String =
        session.submitCookies(payload, userAgent)
    override fun submitInput(payload: String): String = session.submitInput(payload)
    override fun waitLogin(): String = session.waitLogin()
    override fun accountName(): String = session.accountName()
    override fun loggedIn(): Boolean = session.loggedIn()
    override fun historySetUp(): Boolean = session.historySetUp()
    override fun chats(): String = session.chats()
    override fun messages(chatID: String, beforeMS: Long, beforeID: String): String = session.messages(chatID, beforeMS, beforeID)
    override fun send(chatID: String, text: String): String = session.send(chatID, text)
    override fun markRead(chatID: String) = session.markRead(chatID)
    override fun sendFile(
        chatID: String,
        path: String,
        kind: String,
        mime: String,
        name: String,
        width: Long,
        height: Long,
        durationMS: Long,
    ): String = session.sendFile(chatID, path, kind, mime, name, width, height, durationMS)
    override fun retry(messageID: String): String = session.retry(messageID)
    override fun fetch(messageID: String): String = session.fetch(messageID)
    override fun cancel(messageID: String) = session.cancel(messageID)
    override fun touch(messageIDs: String) = session.touch(messageIDs)
    override fun search(query: String): String = session.search(query)
    override fun startChat(personID: String): String = session.startChat(personID)
    override fun createGroup(name: String, personIDs: String): String = session.createGroup(name, personIDs)
    override fun loadOlder(chatID: String): Boolean = session.loadOlder(chatID)
    override fun halted(): String = session.halted()
    override fun acceptRequest(chatID: String) = session.acceptRequest(chatID)
    override fun deleteRequest(chatID: String) = session.deleteRequest(chatID)
    override fun reconnectable(): Boolean = session.reconnectable()
    override fun reconnect() = session.reconnect()
    override fun waitingUntil(): Long = session.waitingUntil()
    override fun linkChat(network: String, chatID: String, isGroup: Boolean) = session.linkChat(network, chatID, isGroup)
    override fun unlinkChat(network: String, chatID: String) = session.unlinkChat(network, chatID)
    override fun backupSetup(folder: BackupFolder, passphrase: String): ByteArray = session.backupSetup(folder, passphrase)
    override fun backupRun(folder: BackupFolder, key: ByteArray, extra: String, scope: String): String =
        session.backupRun(folder, key, extra, scope)
    override fun backupRestore(folder: BackupFolder, passphrase: String, scope: String, confirm: Boolean): String =
        session.backupRestore(folder, passphrase, scope, confirm)
    override fun close() = session.close()
}

/** The start of the engine's error when a restore would merge into chats that are there. */
val BackupNeedsConfirm: String get() = Mobile.BackupNeedsConfirm

/** The start of the engine's error for a passphrase that does not open the folder. */
val BackupWrongPassphrase: String get() = Mobile.BackupWrongPassphrase
