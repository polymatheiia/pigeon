package dev.quemachine.unifiedmessenger

import org.json.JSONArray
import org.json.JSONObject

/** An engine with scripted contents, for tests. Debug builds only. */
class FakeEngineApi : EngineApi {
    var listener: (String) -> Unit = {}

    var haltedCode = ""
    var isLoggedIn = true
    var hasHistory = true
    var sendFailure: String? = null
    var reconnectable = false
    var waitingUntil = 0L
    var reconnects = 0
        private set
    val accepted = mutableListOf<String>()
    val deleted = mutableListOf<String>()

    val markedRead = mutableListOf<String>()
    val sent = mutableListOf<String>()
    var olderRequests = 0
        private set
    var chatReads = 0
        private set

    private class Entry(val name: String, var unread: Boolean, val muted: Boolean, var request: Boolean, val isGroup: Boolean)

    private val chats = linkedMapOf<String, Entry>()
    private val stored = linkedMapOf<String, MutableList<JSONObject>>()

    @Synchronized
    fun addChat(
        chatID: String,
        name: String,
        unread: Boolean = false,
        muted: Boolean = false,
        request: Boolean = false,
        isGroup: Boolean = false,
    ) {
        chats[chatID] = Entry(name, unread, muted, request, isGroup)
        stored.getOrPut(chatID) { mutableListOf() }
    }

    @Synchronized
    fun add(chatID: String, id: String, body: String, timestampMS: Long, fromMe: Boolean = false, status: String = "") {
        stored.getValue(chatID).add(
            JSONObject()
                .put("id", id).put("chatID", chatID).put("senderID", if (fromMe) "me" else "bob")
                .put("senderName", if (fromMe) "" else "Bob").put("body", body).put("status", status)
                .put("timestampMS", timestampMS).put("fromMe", fromMe),
        )
        stored.getValue(chatID).sortBy { it.getLong("timestampMS") }
    }

    /** A message arriving while the app runs. */
    fun deliver(chatID: String, id: String, body: String, timestampMS: Long, notify: Boolean = true) {
        synchronized(this) {
            add(chatID, id, body, timestampMS)
            chats[chatID]?.unread = true
        }
        emit("message", chatID, id, notify)
    }

    fun edit(chatID: String, id: String, body: String) {
        synchronized(this) { stored.getValue(chatID).single { it.getString("id") == id }.put("body", body) }
        emit("message", chatID, id)
    }

    fun unsend(chatID: String, id: String) {
        synchronized(this) { stored.getValue(chatID).removeAll { it.getString("id") == id } }
        emit("message", chatID, id)
    }

    /** The network's answer to a send. */
    fun sendStatus(chatID: String, messageID: String) = emit("send_status", chatID, messageID)

    fun readElsewhere(chatID: String) {
        synchronized(this) { chats[chatID]?.unread = false }
        emit("read", chatID)
    }

    /** A chat deleted somewhere else. */
    fun remove(chatID: String) {
        synchronized(this) {
            chats.remove(chatID)
            stored.remove(chatID)
        }
        emit("chat", chatID)
    }

    fun halt(code: String) {
        haltedCode = code
        emit("state", "")
    }

    private fun emit(type: String, chatID: String, messageID: String = "", notify: Boolean = false) = listener(
        JSONObject().put("type", type).put("chatID", chatID)
            .put("messageID", messageID).put("notify", notify).toString(),
    )

    private fun checkNotHalted() {
        check(haltedCode == "") { "stopped after an account warning" }
    }

    /** What the login calls return, in order. */
    val loginSteps = ArrayDeque<() -> String>()
    var loginsStarted = 0
        private set
    val loginAnswers = java.util.concurrent.CopyOnWriteArrayList<String>()
    var loginFlow = ""
    var loginAgent = ""

    private fun nextStep(): String = synchronized(loginSteps) { loginSteps.removeFirst() }()

    override fun startLogin(flowID: String): String {
        loginFlow = flowID
        loginsStarted++
        return nextStep()
    }

    override fun submitCookies(payload: String, userAgent: String): String {
        loginAnswers.add(payload)
        loginAgent = userAgent
        return nextStep()
    }

    override fun submitInput(payload: String): String {
        loginAnswers.add(payload)
        return nextStep()
    }

    override fun loggedIn() = isLoggedIn
    override fun historySetUp(): Boolean {
        checkNotHalted()
        return hasHistory
    }

    @Synchronized
    override fun chats(): String = JSONArray(
        chats.also { chatReads++ }.map { (id, chat) ->
            val last = stored.getValue(id).lastOrNull()
            JSONObject()
                .put("id", id).put("name", chat.name).put("preview", last?.getString("body") ?: "")
                .put("lastActivityMS", last?.getLong("timestampMS") ?: 0).put("isGroup", chat.isGroup)
                .put("unread", chat.unread).put("muted", chat.muted).put("request", chat.request)
        },
    ).toString()

    /** Pages of two, like the engine's pages of fifty. */
    @Synchronized
    override fun messages(chatID: String, beforeMS: Long): String = JSONArray(
        stored[chatID].orEmpty()
            .filter { beforeMS <= 0 || it.getLong("timestampMS") < beforeMS }
            .takeLast(2),
    ).toString()

    override fun send(chatID: String, text: String): String {
        checkNotHalted()
        sendFailure?.let { error(it) }
        val id = synchronized(this) {
            sent.add(text)
            val id = "sent-${sent.size}"
            add(chatID, id, text, System.currentTimeMillis(), fromMe = true, status = "sent")
            id
        }
        emit("message", chatID)
        return id
    }

    override fun markRead(chatID: String) {
        val changed = synchronized(this) {
            val chat = chats[chatID]
            val was = chat?.unread == true
            chat?.unread = false
            was
        }
        if (changed) emit("read", chatID)
        checkNotHalted()
        synchronized(this) { markedRead.add(chatID) }
    }

    @Synchronized
    override fun acceptRequest(chatID: String) {
        checkNotHalted()
        accepted.add(chatID)
        chats[chatID]?.request = false
    }

    @Synchronized
    override fun deleteRequest(chatID: String) {
        checkNotHalted()
        deleted.add(chatID)
        chats.remove(chatID)
        stored.remove(chatID)
    }

    override fun reconnectable() = reconnectable

    override fun reconnect() {
        reconnects++
    }

    override fun waitingUntil() = waitingUntil

    @Synchronized
    override fun loadOlder(chatID: String): Boolean {
        checkNotHalted()
        olderRequests++
        return true
    }

    override fun halted() = haltedCode
    override fun close() {}
}
