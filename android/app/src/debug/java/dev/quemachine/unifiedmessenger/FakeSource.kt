package dev.quemachine.unifiedmessenger

import org.json.JSONObject

/** A second network with scripted contents, for tests. Debug builds only. */
class FakeSource(override val network: String = "fake", override val label: String = "Fake") : Source {
    var emit: (String) -> Unit = {}

    var chatsError: String? = null
    var sendError: String? = null
    var sendStatus = "sent"

    /** What happens between a send and its answer. */
    var whileSending: () -> Unit = {}

    val sent = mutableListOf<Pair<String, String>>()
    val markedRead = mutableListOf<String>()
    val accepted = mutableListOf<String>()
    val deleted = mutableListOf<String>()

    private val entries = linkedMapOf<String, Chat>()
    private val stored = mutableMapOf<String, MutableList<Message>>()

    @Synchronized
    fun addChat(
        id: String,
        name: String,
        unread: Boolean = false,
        muted: Boolean = false,
        request: Boolean = false,
        isGroup: Boolean = false,
    ) {
        entries[id] = Chat(ChatKey(network, id), name, "", 0, isGroup, unread, muted, request)
        stored.getOrPut(id) { mutableListOf() }
    }

    /** A message arriving while the app runs. */
    fun deliver(chatID: String, id: String, body: String, timestampMS: Long, notify: Boolean = true) {
        synchronized(this) {
            add(chatID, Message(id, "Carol", body, "", timestampMS, false))
            change(chatID) { it.copy(unread = true) }
        }
        announce("message", chatID, id, notify)
    }

    fun readElsewhere(chatID: String) {
        change(chatID) { it.copy(unread = false) }
        announce("read", chatID)
    }

    private fun add(chatID: String, message: Message) {
        val messages = stored.getValue(chatID)
        messages.add(message)
        messages.sortBy { it.timestampMS }
        val last = messages.last()
        change(chatID) { it.copy(preview = last.body, lastActivityMS = last.timestampMS) }
    }

    @Synchronized
    private fun change(chatID: String, edit: (Chat) -> Chat) {
        entries[chatID] = edit(entries.getValue(chatID))
    }

    private fun announce(type: String, chatID: String, messageID: String = "", notify: Boolean = false) = emit(
        JSONObject().put("type", type).put("network", network).put("chatID", chatID)
            .put("messageID", messageID).put("notify", notify).toString(),
    )

    @Synchronized
    override fun chats(): List<Chat> {
        chatsError?.let { error(it) }
        return entries.values.toList()
    }

    @Synchronized
    override fun messages(chatID: String, beforeMS: Long): List<Message> =
        stored[chatID].orEmpty().filter { beforeMS <= 0 || it.timestampMS < beforeMS }

    override fun loadOlder(chatID: String) = true

    override fun send(chatID: String, text: String): String {
        sendError?.let { error(it) }
        val id = synchronized(this) {
            sent.add(chatID to text)
            val id = "sent-${sent.size}"
            add(chatID, Message(id, "", text, sendStatus, System.currentTimeMillis(), true))
            id
        }
        announce("message", chatID, id)
        whileSending()
        return id
    }

    @Synchronized
    override fun markRead(chatID: String) {
        markedRead.add(chatID)
        change(chatID) { it.copy(unread = false) }
    }

    @Synchronized
    override fun acceptRequest(chatID: String) {
        accepted.add(chatID)
        change(chatID) { it.copy(request = false) }
    }

    @Synchronized
    override fun deleteRequest(chatID: String) {
        deleted.add(chatID)
        entries.remove(chatID)
        stored.remove(chatID)
    }

    override fun state() = SourceState()
    override fun reconnect() {}
}
