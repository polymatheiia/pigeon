package dev.quemachine.unifiedmessenger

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

    // Search, pin, snooze and scheduled messages. A network the engine does not run is kept here too:
    // pins and snoozes are by (network, chat), and Messenger's engine is where they live.
    fun searchAll(query: String): String = "[]"
    fun pin(network: String, chatID: String, pinned: Boolean) {}
    fun snooze(network: String, chatID: String, untilMS: Long) {}
    fun unsnooze(network: String, chatID: String) {}
    fun organiseState(): String = """{"pinned":[],"snoozed":[]}"""

    /** The chats whose snooze ended and whose reminder was not shown, as JSON. */
    fun dueReminders(): String = "[]"
    fun reminded(network: String, chatID: String) {}

    /** When the next snooze ends or scheduled message is due, in unix milliseconds, or 0. */
    fun nextDueMS(): Long = 0
    fun schedule(chatID: String, text: String, atMS: Long): String = throw UnsupportedOperationException("no scheduling")
    fun scheduledMessages(): String = "[]"
    fun editScheduled(id: String, text: String) {}
    fun moveScheduled(id: String, atMS: Long) {}
    fun cancelScheduled(id: String) {}
    fun sendScheduledNow(id: String): String = throw UnsupportedOperationException("no scheduling")
    fun runDue() {}
    fun scheduledNotices(): String = "[]"
    fun scheduledNoticed(id: String) {}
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
    override fun searchAll(query: String): String = session.searchAll(query)
    override fun pin(network: String, chatID: String, pinned: Boolean) = session.pin(network, chatID, pinned)
    override fun snooze(network: String, chatID: String, untilMS: Long) = session.snooze(network, chatID, untilMS)
    override fun unsnooze(network: String, chatID: String) = session.unsnooze(network, chatID)
    override fun organiseState(): String = session.organiseState()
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
