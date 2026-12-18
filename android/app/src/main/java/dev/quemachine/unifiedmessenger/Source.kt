package dev.quemachine.unifiedmessenger

import org.json.JSONArray
import org.json.JSONObject

private const val MESSENGER = "messenger"

/** What a failed createGroup's message starts with when the group may be on the network already. */
const val GROUP_MAYBE_CREATED = "group-maybe-created:"

/** True after a createGroup that may have made the group: asking again could make a second one. */
fun Throwable.groupMaybeCreated() = message?.startsWith(GROUP_MAYBE_CREATED) == true

/** Why a network is not connected, if it is not. */
data class SourceState(val stopped: String = "", val reconnectable: Boolean = false, val waitingUntilMS: Long = 0)

/** Something changed. It never carries message text. */
data class SourceEvent(
    val type: String,
    val key: ChatKey,
    val messageID: String,
    val notify: Boolean,
    val status: String,
    /** In a "reaction" event: the emoji and who reacted. */
    val emoji: String = "",
    val name: String = "",
)

/** The Go engine names no network: its events are Messenger's. */
fun parseEvent(json: String): SourceEvent = JSONObject(json).let {
    SourceEvent(
        it.getString("type"),
        ChatKey(it.optString("network").ifEmpty { MESSENGER }, it.optString("chatID")),
        it.optString("messageID"),
        it.optBoolean("notify"),
        it.optString("status"),
        it.optString("emoji"),
        it.optString("name"),
    )
}

/** What a voice message is recorded as, and sent under, in a network's chats. */
enum class VoiceFormat(val mime: String, val fileName: String) {
    M4A("audio/mp4", "voice.m4a"),
    OGG_OPUS("audio/ogg; codecs=opus", "voice.ogg"),
}

/** One network, as the screens use it. Calls block; none belongs on the main thread. */
interface Source {
    val network: String
    val label: String

    /** The one voice format its chats take without conversion. */
    val voice: VoiceFormat get() = VoiceFormat.M4A
    fun chats(): List<Chat>

    /**
     * A page of stored messages before the one with time beforeMS and ID beforeID, oldest first. Zero means the
     * newest page. Messages the network stamped alike are told apart by ID, so none is skipped between pages.
     */
    fun messages(chatID: String, beforeMS: Long, beforeID: String = ""): List<Message>

    /** True means there is nothing older. */
    fun loadOlder(chatID: String): Boolean

    /** Returns the sent message's ID. */
    fun send(chatID: String, text: String): String

    /**
     * Message actions. Each returns once the network answered, and throws with the reason if it did not: nothing has
     * changed then. [reply] returns the new message's ID, as [send] does. What the network allows on a message is in
     * [Message.actions]; a network that cannot do one of these refuses it.
     */
    fun react(messageID: String, emoji: String): Unit = throw UnsupportedOperationException("Reactions are not supported here")
    fun unreact(messageID: String, emoji: String): Unit = throw UnsupportedOperationException("Reactions are not supported here")
    fun reply(messageID: String, text: String): String = throw UnsupportedOperationException("Replies are not supported here")
    fun edit(messageID: String, text: String): Unit = throw UnsupportedOperationException("Editing is not supported here")
    fun unsend(messageID: String): Unit = throw UnsupportedOperationException("Unsending is not supported here")

    /**
     * Sends the file at path once and returns the sent message's ID. It returns once the
     * engine has copied the file and queued the message, which is pending: the upload
     * runs after that, and the message's status says how it ended. The copy takes
     * time, so the caller runs it off the main thread. width and height are the
     * picture's and durationMS the recording's, 0 where unknown.
     */
    fun sendFile(
        chatID: String,
        path: String,
        kind: MediaKind,
        mime: String,
        name: String,
        width: Int = 0,
        height: Int = 0,
        durationMS: Long = 0,
    ): String

    /** Sends a failed message again and returns the new one's ID. */
    fun retry(messageID: String): String

    /** The path of the message's file. Downloads it unless it is cached, reporting progress events as it goes. */
    fun fetch(messageID: String): String

    /** Stops the download of the message's file. The fetch calls for it fail. */
    fun cancel(messageID: String)

    /** Notes that these messages' cached files were just seen, so the cache keeps them longer. Local: no request. */
    fun touch(messageIDs: List<String>)
    fun search(query: String): List<Person>

    /** Returns the chat's ID. */
    fun startChat(personID: String): String

    /** Returns the chat's ID. A failure for which [groupMaybeCreated] is true may have made the group. */
    fun createGroup(name: String, personIDs: List<String>): String

    /** What a group here is not, said before it is made. */
    val groupNotice: String

    /** What deleting a request does, said before it is deleted. */
    val requestDeleteNote: String get() = "It is deleted on $label too."

    /** The largest file a chat here takes, as far as this network goes. The engine may allow less in some chats. */
    val maxFileBytes: Long
    fun markRead(chatID: String)

    /** The path of the picture of the person in a one-to-one chat, "" when there is none. Local unless asked for the first time. */
    fun profilePicture(chatID: String): String = ""
    fun acceptRequest(chatID: String)
    fun deleteRequest(chatID: String)
    fun state(): SourceState
    fun reconnect()

    /** Stops what the source runs in the background. */
    fun close() {}

    /** True while a screen of the app is shown, false once none is: for a network that shows the owner as online. */
    fun foreground(on: Boolean) {}
}

/** Logging in stays on the engine. */
class MessengerSource(private val api: EngineApi) : Source {
    override val network = MESSENGER
    override val label = "Messenger"
    override fun chats() = parseChats(api.chats(), network)
    override fun messages(chatID: String, beforeMS: Long, beforeID: String) = parseMessages(api.messages(chatID, beforeMS, beforeID))
    override fun loadOlder(chatID: String) = api.loadOlder(chatID)
    override fun send(chatID: String, text: String) = api.send(chatID, text)
    override fun react(messageID: String, emoji: String) = api.react(messageID, emoji)
    override fun unreact(messageID: String, emoji: String) = api.unreact(messageID, emoji)
    override fun reply(messageID: String, text: String) = api.reply(messageID, text)
    override fun edit(messageID: String, text: String) = api.edit(messageID, text)
    override fun unsend(messageID: String) = api.unsend(messageID)
    override fun sendFile(
        chatID: String,
        path: String,
        kind: MediaKind,
        mime: String,
        name: String,
        width: Int,
        height: Int,
        durationMS: Long,
    ) = api.sendFile(chatID, path, kind.name.lowercase(), mime, name, width.toLong(), height.toLong(), durationMS)
    override fun retry(messageID: String) = api.retry(messageID)
    override fun fetch(messageID: String) = api.fetch(messageID)
    override fun cancel(messageID: String) = api.cancel(messageID)
    override fun touch(messageIDs: List<String>) = api.touch(JSONArray(messageIDs).toString())
    override fun search(query: String) = parsePeople(api.search(query))
    override fun startChat(personID: String) = api.startChat(personID)
    override fun createGroup(name: String, personIDs: List<String>) = api.createGroup(name, JSONArray(personIDs).toString())
    override val groupNotice = "not end-to-end encrypted"
    override val maxFileBytes = 100_000_000L
    override fun markRead(chatID: String) = api.markRead(chatID)
    override fun profilePicture(chatID: String) = api.profilePicture(chatID)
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
            runCatching { source.chats() }.fold({ chats += it.filter { chat -> !chat.archived } }, { failures += it.message ?: it.toString() })
        }
        return chats.sortedByDescending { it.lastActivityMS } to failures
    }

    /**
     * The chats of every network but Messenger, as the engine is told of them, once each is a person there
     * (a group has none), and what went wrong with the networks that are missing.
     */
    private fun external(api: EngineApi): Pair<List<Chat>, List<String>> {
        val failures = mutableListOf<String>()
        val chats = mutableListOf<Chat>()
        for (source in sources.filter { it.network != MESSENGER }) {
            runCatching { source.chats() }.fold({ chats += it }, { failures += it.message ?: it.toString() })
        }
        for (chat in chats) {
            if (Engine.linked.add(chat.key)) {
                runCatching { api.linkChat(chat.key.network, chat.key.id, chat.isGroup) }.onFailure { Engine.linked.remove(chat.key) }
            }
        }
        return chats to failures
    }

    private fun externalJSON(chats: List<Chat>) = JSONArray(chats.map { it.toMemberJSON() }).toString()

    /**
     * One row per person, newest first. api is Messenger's engine, which keeps who is who for every network.
     * The second list says what went wrong with the networks that are missing.
     */
    fun rows(api: EngineApi): Pair<List<PersonRow>, List<String>> {
        val (outside, failures) = external(api)
        return runCatching { parsePeopleRows(api.people(externalJSON(outside))) }.fold({ it to failures }, {
            // Messenger's own failure leaves the others in view.
            outside.map { chat ->
                PersonRow(0, chat.name, chat.preview, chat.lastActivityMS, chat.unread, chat.muted, chat.request, chat.key, listOf(chat))
            }.filter { !it.members[0].archived }.sortedByDescending { it.lastActivityMS } to failures + (it.message ?: it.toString())
        })
    }

    fun suggestions(api: EngineApi): List<Suggestion> {
        val (outside, _) = external(api)
        return parseSuggestions(api.suggestions(externalJSON(outside)))
    }

    fun replyTargets(api: EngineApi, personID: Long): ReplyTargets {
        val (outside, _) = external(api)
        return parseReplyTargets(api.replyTargets(personID, externalJSON(outside)))
    }
}
