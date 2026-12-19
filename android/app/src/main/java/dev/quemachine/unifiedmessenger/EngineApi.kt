package dev.quemachine.unifiedmessenger

import dev.quemachine.unifiedmessenger.mobile.BackupFolder
import dev.quemachine.unifiedmessenger.mobile.Mobile
import dev.quemachine.unifiedmessenger.mobile.Session

/** Logging in and what the engine says about its connection. */
interface EngineLogin {
    fun startLogin(flowID: String): String
    fun submitCookies(payload: String, userAgent: String): String
    fun submitInput(payload: String): String

    /** Waits for the code a display_and_wait step shows to be entered on the phone; returns the next step. */
    fun waitLogin(): String

    /** The account's phone number as "+digits", or "" when there is none. */
    fun accountName(): String
    fun loggedIn(): Boolean
    fun historySetUp(): Boolean

    /** Why the engine stopped, or "" if it did not. */
    fun halted(): String

    /** True after a stop that says nothing about the account. */
    fun reconnectable(): Boolean
    fun reconnect()

    /** When the engine will connect, in unix milliseconds, or 0. */
    fun waitingUntil(): Long
}

/** Chats and their messages, requests, and finding people or messages. */
interface EngineChats {
    fun chats(): String
    fun messages(chatID: String, beforeMS: Long, beforeID: String): String
    fun markRead(chatID: String)

    /** True means there is nothing older. */
    fun loadOlder(chatID: String): Boolean
    fun acceptRequest(chatID: String)
    fun deleteRequest(chatID: String)

    /** The people found, as JSON. */
    fun search(query: String): String
    fun startChat(personID: String): String

    /** personIDs is a JSON array. */
    fun createGroup(name: String, personIDs: String): String

    /** The path of the picture of the person in a one-to-one chat, "" when there is none. Asks the network once. */
    fun profilePicture(chatID: String): String

    /** Chats by name and messages by text, as JSON. A network the engine does not run is kept here too. */
    fun searchAll(query: String): String
}

/** Sending, and what can be done to a sent or received message. */
interface EngineMessaging {
    fun send(chatID: String, text: String): String

    /** Message actions: each returns once the network answered and throws with the reason if it did not. */
    fun react(messageID: String, emoji: String)
    fun unreact(messageID: String, emoji: String)
    fun reply(messageID: String, text: String): String
    fun edit(messageID: String, text: String)
    fun unsend(messageID: String)

    /**
     * Returns once the file is copied and the message queued, pending; the upload runs after that.
     * The three numbers are 0 where the app does not know them.
     */
    fun sendFile(chatID: String, path: String, kind: String, mime: String, name: String, width: Long, height: Long, durationMS: Long): String
    fun retry(messageID: String): String
}

/** Files of messages. */
interface EngineMedia {
    /** The path of the message's file, downloaded first unless it is cached. */
    fun fetch(messageID: String): String
    fun cancel(messageID: String)

    /** Notes that the files of these messages (a JSON array of IDs) were just seen. */
    fun touch(messageIDs: String)
}

/** Messages written now to be sent later. */
interface EngineScheduling {
    fun schedule(chatID: String, text: String, atMS: Long): String = throw UnsupportedOperationException("no scheduling")
    fun scheduledMessages(): String
    fun editScheduled(id: String, text: String)
    fun moveScheduled(id: String, atMS: Long)
    fun cancelScheduled(id: String)
    fun sendScheduledNow(id: String): String = throw UnsupportedOperationException("no scheduling")
    fun runDue()
    fun scheduledNotices(): String
    fun scheduledNoticed(id: String)

    /** When the next snooze ends or scheduled message is due, in unix milliseconds, or 0. */
    fun nextDueMS(): Long = 0
}

/** Backup of the engine's own store to a folder. The calls of a network that has no backup fail. */
interface EngineBackup {
    /** Makes the folder a backup folder, or checks the passphrase against one that is, and returns the key to keep. */
    fun backupSetup(folder: BackupFolder, passphrase: String): ByteArray = throw UnsupportedOperationException()

    /** One backup run. extra is a JSON object of strings; scope names this engine in the folder. Returns JSON. */
    fun backupRun(folder: BackupFolder, key: ByteArray, extra: String, scope: String): String =
        throw UnsupportedOperationException()

    /** Stops the backup run or restore that is going, between two pieces; does nothing when none is. Does not block. */
    fun backupCancel() {}

    /** Adds the backup to what is here; with chats here it fails with [BackupNeedsConfirm] unless confirmed. Returns JSON. */
    fun backupRestore(folder: BackupFolder, passphrase: String, scope: String, confirm: Boolean): String =
        throw UnsupportedOperationException()

    /** The same with the key [backupSetup] returned, for an account added after the restore: no passphrase is kept to ask with. */
    fun backupRestoreWithKey(folder: BackupFolder, key: ByteArray, scope: String, confirm: Boolean): String =
        throw UnsupportedOperationException()
}

/**
 * One network's engine, as its [Source] uses it: login state, chats, messages, files, scheduled messages and backup.
 * Messenger's, WhatsApp's and Instagram's engines each are one.
 */
interface EngineNetwork : EngineLogin, EngineChats, EngineMessaging, EngineMedia, EngineScheduling, EngineBackup {
    fun close()
}

/**
 * Who is who, across networks: persons, the links between chats, and what the owner pinned and snoozed. Messenger's
 * engine keeps it for every network.
 */
interface EngineRegistry {
    /** Records that a chat of a network the engine does not run (Telegram) is a person here. Groups have none. */
    fun linkChat(network: String, chatID: String, isGroup: Boolean)

    /**
     * Tells the engine what a network's chats are now (a JSON array of chats), replacing what it knew of them. The engine
     * gives each one-to-one chat it did not know a person. Messenger's are the engine's own and are not told.
     */
    fun networkChanged(network: String, chats: String)

    /** The inbox as JSON, one row per person, from the chats the networks last told. */
    fun people(): String

    /** The pairs of chats that may be one person, as JSON. Nothing is linked by it. */
    fun suggestions(): String
    fun dismissSuggestion(networkA: String, chatA: String, networkB: String, chatB: String)

    /** Where a reply to the person may go, as JSON. */
    fun replyTargets(personID: Long): String

    /** Fails unless the chat is one of the person's: the check before a send on any network. */
    fun checkReplyTarget(personID: Long, network: String, chatID: String)
    fun linkChats(networkA: String, chatA: String, networkB: String, chatB: String)
    fun splitChat(network: String, chatID: String)

    /** The person a chat belongs to, 0 for a group or a chat that has none. */
    fun personOf(network: String, chatID: String): Long
    fun setPersonName(personID: Long, name: String)

    /** Empty strings go back to the newest chat's picture. */
    fun setPersonPicture(personID: Long, network: String, chatID: String)

    // Pins and snoozes are by (network, chat), and Messenger's engine is where they live.
    fun pin(network: String, chatID: String, pinned: Boolean)
    fun snooze(network: String, chatID: String, untilMS: Long)
    fun unsnooze(network: String, chatID: String)
    fun organiseState(): String

    /** The chats whose snooze ended and whose reminder was not shown, as JSON. */
    fun dueReminders(): String
    fun reminded(network: String, chatID: String)
}

/** Folders: named groups of people, kept by the engine. A person is in a folder by hand or by its rules. */
interface EngineFolders {
    /** The folders in order, as JSON for [parseFolders]. */
    fun folders(): String

    /** The rows of a folder in the order of the inbox, as JSON for [parsePeopleRows]. Fails for a folder that is not there. */
    fun folderPeople(folderID: Long): String

    /** Adds a folder after the others and returns its ID. Fails for a blank name, "All" (the tab bar's own) or one another folder has. */
    fun createFolder(name: String, icon: String, rules: FolderRules): Long
    fun renameFolder(folderID: Long, name: String, icon: String)
    fun setFolderRules(folderID: Long, rules: FolderRules)

    /** One place up or down; at either end nothing changes. */
    fun moveFolder(folderID: Long, up: Boolean)
    fun deleteFolder(folderID: Long)

    /** Fails for person 0: a group has no person. */
    fun addToFolder(folderID: Long, personID: Long)

    /** In a folder whose rules would take the person in, this keeps them out; adding brings them back. */
    fun removeFromFolder(folderID: Long, personID: Long)

    /** Adds a chat: its person if it has one, else the chat itself. This is how a group is added. */
    fun addChatToFolder(folderID: Long, network: String, chatID: String)

    /** Takes a chat, or its person, out of a folder; as [removeFromFolder] in a folder with rules. */
    fun removeChatFromFolder(folderID: Long, network: String, chatID: String)
}

/**
 * The engine as the screens use it: a copy of the Go binding, so that tests can put a fake behind it. It is the parts
 * above together; a caller takes only the part it needs. Calls block; none belongs on the main thread.
 */
interface EngineApi : EngineNetwork, EngineRegistry, EngineFolders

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
    override fun react(messageID: String, emoji: String) = session.react(messageID, emoji)
    override fun unreact(messageID: String, emoji: String) = session.unreact(messageID, emoji)
    override fun reply(messageID: String, text: String): String = session.reply(messageID, text)
    override fun edit(messageID: String, text: String) = session.edit(messageID, text)
    override fun unsend(messageID: String) = session.unsend(messageID)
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
    override fun networkChanged(network: String, chats: String) = session.networkChanged(network, chats)
    override fun people(): String = session.people()
    override fun suggestions(): String = session.suggestions()
    override fun dismissSuggestion(networkA: String, chatA: String, networkB: String, chatB: String) =
        session.dismissSuggestion(networkA, chatA, networkB, chatB)
    override fun replyTargets(personID: Long): String = session.replyTargets(personID)
    override fun checkReplyTarget(personID: Long, network: String, chatID: String) =
        session.checkReplyTarget(personID, network, chatID)
    override fun linkChats(networkA: String, chatA: String, networkB: String, chatB: String) =
        session.linkChats(networkA, chatA, networkB, chatB)
    override fun splitChat(network: String, chatID: String) = session.splitChat(network, chatID)
    override fun personOf(network: String, chatID: String): Long = session.personOf(network, chatID)
    override fun setPersonName(personID: Long, name: String) = session.setPersonName(personID, name)
    override fun setPersonPicture(personID: Long, network: String, chatID: String) =
        session.setPersonPicture(personID, network, chatID)
    override fun profilePicture(chatID: String): String = session.profilePicture(chatID)
    override fun backupSetup(folder: BackupFolder, passphrase: String): ByteArray = session.backupSetup(folder, passphrase)
    override fun backupRun(folder: BackupFolder, key: ByteArray, extra: String, scope: String): String =
        session.backupRun(folder, key, extra, scope)
    override fun backupCancel() = session.backupCancel()
    override fun backupRestore(folder: BackupFolder, passphrase: String, scope: String, confirm: Boolean): String =
        session.backupRestore(folder, passphrase, scope, confirm)
    override fun backupRestoreWithKey(folder: BackupFolder, key: ByteArray, scope: String, confirm: Boolean): String =
        session.backupRestoreWithKey(folder, key, scope, confirm)
    override fun searchAll(query: String): String = session.searchAll(query)
    override fun pin(network: String, chatID: String, pinned: Boolean) = session.pin(network, chatID, pinned)
    override fun snooze(network: String, chatID: String, untilMS: Long) = session.snooze(network, chatID, untilMS)
    override fun unsnooze(network: String, chatID: String) = session.unsnooze(network, chatID)
    override fun organiseState(): String = session.organiseState()
    override fun folders(): String = session.folders()
    override fun folderPeople(folderID: Long): String = session.folderPeople(folderID)
    override fun createFolder(name: String, icon: String, rules: FolderRules): Long = session.createFolder(name, icon, rules.toJSON())
    override fun renameFolder(folderID: Long, name: String, icon: String) = session.renameFolder(folderID, name, icon)
    override fun setFolderRules(folderID: Long, rules: FolderRules) = session.setFolderRules(folderID, rules.toJSON())
    override fun moveFolder(folderID: Long, up: Boolean) = session.moveFolder(folderID, up)
    override fun deleteFolder(folderID: Long) = session.deleteFolder(folderID)
    override fun addToFolder(folderID: Long, personID: Long) = session.addToFolder(folderID, personID)
    override fun removeFromFolder(folderID: Long, personID: Long) = session.removeFromFolder(folderID, personID)
    override fun addChatToFolder(folderID: Long, network: String, chatID: String) = session.addChatToFolder(folderID, network, chatID)
    override fun removeChatFromFolder(folderID: Long, network: String, chatID: String) =
        session.removeChatFromFolder(folderID, network, chatID)
    override fun dueReminders(): String = session.dueReminders()
    override fun reminded(network: String, chatID: String) = session.reminded(network, chatID)
    override fun nextDueMS(): Long = session.nextDueMS()
    override fun schedule(chatID: String, text: String, atMS: Long): String = session.schedule(chatID, text, atMS)
    override fun scheduledMessages(): String = session.scheduledMessages()
    override fun editScheduled(id: String, text: String) = session.editScheduled(id, text)
    override fun moveScheduled(id: String, atMS: Long) = session.moveScheduled(id, atMS)
    override fun cancelScheduled(id: String) = session.cancelScheduled(id)
    override fun sendScheduledNow(id: String): String = session.sendScheduledNow(id)
    override fun runDue() = session.runDue()
    override fun scheduledNotices(): String = session.scheduledNotices()
    override fun scheduledNoticed(id: String) = session.scheduledNoticed(id)
    override fun close() = session.close()
}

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
