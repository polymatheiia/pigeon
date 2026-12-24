package dev.polymatheiia.pigeon

import dev.polymatheiia.pigeon.mobile.BackupFolder
import dev.polymatheiia.pigeon.mobile.Mobile
import dev.polymatheiia.pigeon.mobile.Session

class RealEngine(private val session: Session) : EngineApi {
    override fun startLogin(flowID: String): String = session.startLogin(flowID)
    override fun logInAgain(confirm: String, flowID: String): String = session.logInAgain(confirm, flowID)
    override fun submitCookies(payload: String, userAgent: String): String =
        session.submitCookies(payload, userAgent)
    override fun submitInput(payload: String): String = session.submitInput(payload)
    override fun waitLogin(): String = session.waitLogin()
    override fun cancelLogin() = session.cancelLogin()
    override fun historyState(): String = session.historyState()
    override fun retryHistory() = session.retryHistory()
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
    override fun declineCall(messageID: String) = session.declineCall(messageID)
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
    override fun nothingOlder(chatID: String): Boolean = session.nothingOlder(chatID)
    override fun halted(): String = session.halted()
    override fun acceptRequest(chatID: String) = session.acceptRequest(chatID)
    override fun deleteRequest(chatID: String) = session.deleteRequest(chatID)
    override fun reconnectable(): Boolean = session.reconnectable()
    override fun reconnect() = session.reconnect()
    override fun resume(confirm: String) = session.resume(confirm)
    override fun logOut(confirm: String): Boolean = session.logOut(confirm)
    override fun waitingUntil(): Long = session.waitingUntil()
    override fun linkChat(network: String, chatID: String, isGroup: Boolean) = session.linkChat(network, chatID, isGroup)
    override fun networkChanged(network: String, chats: String) = session.networkChanged(network, chats)
    override fun forgetNetwork(network: String) = session.forgetNetwork(network)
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
    override fun setBackupDisappearing(keep: Boolean) = session.setBackupDisappearing(keep)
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
