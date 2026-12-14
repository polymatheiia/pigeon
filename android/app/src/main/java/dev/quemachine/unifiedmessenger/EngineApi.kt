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
    fun loggedIn(): Boolean
    fun historySetUp(): Boolean
    fun chats(): String
    fun messages(chatID: String, beforeMS: Long): String
    fun send(chatID: String, text: String): String
    fun markRead(chatID: String)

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
    fun close()
}

class RealEngine(private val session: Session) : EngineApi {
    override fun startLogin(flowID: String): String = session.startLogin(flowID)
    override fun submitCookies(payload: String, userAgent: String): String =
        session.submitCookies(payload, userAgent)
    override fun submitInput(payload: String): String = session.submitInput(payload)
    override fun loggedIn(): Boolean = session.loggedIn()
    override fun historySetUp(): Boolean = session.historySetUp()
    override fun chats(): String = session.chats()
    override fun messages(chatID: String, beforeMS: Long): String = session.messages(chatID, beforeMS)
    override fun send(chatID: String, text: String): String = session.send(chatID, text)
    override fun markRead(chatID: String) = session.markRead(chatID)
    override fun loadOlder(chatID: String): Boolean = session.loadOlder(chatID)
    override fun halted(): String = session.halted()
    override fun acceptRequest(chatID: String) = session.acceptRequest(chatID)
    override fun deleteRequest(chatID: String) = session.deleteRequest(chatID)
    override fun reconnectable(): Boolean = session.reconnectable()
    override fun reconnect() = session.reconnect()
    override fun waitingUntil(): Long = session.waitingUntil()
    override fun close() = session.close()
}
