package dev.polymatheiia.pigeon

import dev.polymatheiia.pigeon.mobile.BackupFolder
import dev.polymatheiia.pigeon.mobile.Mobile
import dev.polymatheiia.pigeon.mobile.Session

/** The confirmation the engine asks for before a login ends a stop. */
const val CHECKED_ACCOUNT = "I checked the account"

/** The confirmation the engine asks for before it logs out and removes what is here. */
const val LOG_OUT = "log out and delete the chats here"

/** Logging in and what the engine says about its connection. */
interface EngineLogin {
    fun startLogin(flowID: String): String

    /**
     * Begins a login that ends a stop the engine recorded, and keeps the stored chats. [confirm] is what the owner
     * confirmed: [CHECKED_ACCOUNT]. Until the network takes the cookies the engine stays stopped.
     */
    fun logInAgain(confirm: String, flowID: String): String
    fun submitCookies(payload: String, userAgent: String): String
    fun submitInput(payload: String): String

    /** Waits for the code a display_and_wait step shows to be entered on the phone; returns the next step. */
    fun waitLogin(): String

    /** Gives up a QR login, also one that waits for the scan, which then fails. Waits until that has ended. */
    fun cancelLogin() {}

    /**
     * How the history that Signal's phone hands over after a login is going: "pending", "done", "failed", "none" (none
     * will come), or "" with nothing to hand over. A change comes as a "history" event.
     */
    fun historyState(): String = ""

    /** Waits for that history again after "failed". It connects anew. */
    fun retryHistory() {}

    /** The account's phone number as "+digits", or "" when there is none. */
    fun accountName(): String
    fun loggedIn(): Boolean
    fun historySetUp(): Boolean

    /** Why the engine stopped, or "" if it did not. */
    fun halted(): String

    /** True after a stop that says nothing about the account. */
    fun reconnectable(): Boolean
    fun reconnect()

    /** Starts the engine again after a stop it recorded, on the stored login. [confirm] as in [logInAgain]. */
    fun resume(confirm: String)

    /**
     * Ends the session on the network and removes the login, the chats and their files from this phone. False when the
     * network did not confirm it: the owner then removes this device in the network's own app. [confirm]: [LOG_OUT].
     */
    fun logOut(confirm: String): Boolean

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

    /** Whether what is stored already says that [loadOlder] has nothing to bring. The network is not asked. */
    fun nothingOlder(chatID: String): Boolean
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

    /** Turns down a call that rings, by its line's message. Returns once the network took it; throws with the reason if it did not. */
    fun declineCall(messageID: String)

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

    /** Whether the next runs keep the messages that disappear, until their time. Left out unless this was called with true. */
    fun setBackupDisappearing(keep: Boolean) {}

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

    /** Removes the links, and what was organised and scheduled, of a network that was logged out of. Not Messenger's: its log out does it. */
    fun forgetNetwork(network: String)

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
