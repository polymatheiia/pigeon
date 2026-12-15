package dev.quemachine.unifiedmessenger

import org.json.JSONObject

private const val MESSENGER = "messenger"

/** Why a network is not connected, if it is not. */
data class SourceState(val stopped: String = "", val reconnectable: Boolean = false, val waitingUntilMS: Long = 0)

/** Something changed. It never carries message text. */
data class SourceEvent(val type: String, val key: ChatKey, val messageID: String, val notify: Boolean, val status: String)

/** The Go engine names no network: its events are Messenger's. */
fun parseEvent(json: String): SourceEvent = JSONObject(json).let {
    SourceEvent(
        it.getString("type"),
        ChatKey(it.optString("network").ifEmpty { MESSENGER }, it.optString("chatID")),
        it.optString("messageID"),
        it.optBoolean("notify"),
        it.optString("status"),
    )
}

/** One network, as the screens use it. Calls block; none belongs on the main thread. */
interface Source {
    val network: String
    val label: String
    fun chats(): List<Chat>

    /** A page of stored messages older than beforeMS, oldest first. Zero means the newest page. */
    fun messages(chatID: String, beforeMS: Long): List<Message>

    /** True means there is nothing older. */
    fun loadOlder(chatID: String): Boolean

    /** Returns the sent message's ID. */
    fun send(chatID: String, text: String): String
    fun markRead(chatID: String)
    fun acceptRequest(chatID: String)
    fun deleteRequest(chatID: String)
    fun state(): SourceState
    fun reconnect()
}

/** Logging in stays on the engine. */
class MessengerSource(private val api: EngineApi) : Source {
    override val network = MESSENGER
    override val label = "Messenger"
    override fun chats() = parseChats(api.chats(), network)
    override fun messages(chatID: String, beforeMS: Long) = parseMessages(api.messages(chatID, beforeMS))
    override fun loadOlder(chatID: String) = api.loadOlder(chatID)
    override fun send(chatID: String, text: String) = api.send(chatID, text)
    override fun markRead(chatID: String) = api.markRead(chatID)
    override fun acceptRequest(chatID: String) = api.acceptRequest(chatID)
    override fun deleteRequest(chatID: String) = api.deleteRequest(chatID)
    override fun state() = SourceState(api.halted(), api.reconnectable(), api.waitingUntil())
    override fun reconnect() = api.reconnect()
}

/** All networks as one list. */
class Inbox(val sources: List<Source>) {
    fun source(network: String): Source = sources.first { it.network == network }

    /** Newest first, and what went wrong with the networks that are missing from it. */
    fun chats(): Pair<List<Chat>, List<String>> {
        val chats = mutableListOf<Chat>()
        val failures = mutableListOf<String>()
        for (source in sources) {
            runCatching { source.chats() }.fold({ chats += it }, { failures += it.message ?: it.toString() })
        }
        return chats.sortedByDescending { it.lastActivityMS } to failures
    }
}
