package dev.quemachine.unifiedmessenger

import org.json.JSONArray
import org.json.JSONObject

// The names are the ones the Go side writes.

/** A chat is this pair everywhere: two networks may use the same id. */
data class ChatKey(val network: String, val id: String)

data class Chat(
    val key: ChatKey,
    val name: String,
    val preview: String,
    val lastActivityMS: Long,
    val isGroup: Boolean = false,
    val unread: Boolean = false,
    val muted: Boolean = false,
    val request: Boolean = false,
    /** Pinned rows stay at the top. Filled in by [Organise], never by a source. */
    val pinned: Boolean = false,
    /** When the snooze ends, 0 if the chat is not snoozed. */
    val snoozedUntilMS: Long = 0,
    /** The snooze ended: the row sits at the top until the thread is opened. */
    val woken: Boolean = false,
) {
    /** Put off: out of All and Unread, and silent. */
    val snoozed get() = snoozedUntilMS > 0 && !woken
}

enum class MediaKind { PHOTO, VIDEO, VOICE, AUDIO, FILE }

/** A message's file. path is empty until the file is on the phone. width, height and durationMS are 0 where unknown. */
data class Media(
    val kind: MediaKind,
    val name: String,
    val mime: String,
    val size: Long,
    val path: String,
    val width: Int = 0,
    val height: Int = 0,
    val durationMS: Long = 0,
)

/** Someone a search found. */
data class Person(val id: String, val name: String)

data class Message(
    val id: String,
    val senderName: String,
    val body: String,
    val status: String,
    val timestampMS: Long,
    val fromMe: Boolean,
    val media: Media? = null,
)

data class Cookie(val id: String, val name: String, val domain: String, val required: Boolean)

data class Field(val id: String, val name: String, val options: List<String>)

data class Step(
    val type: String,
    val instructions: String,
    val url: String,
    val userAgent: String,
    val waitForURLPattern: String,
    val cookies: List<Cookie>,
    val fields: List<Field>,
    /** "code" on a display_and_wait step, and then displayData is the code. */
    val display: String = "",
    val displayData: String = "",
)

private fun <T> JSONArray.map(read: (Int) -> T): List<T> = (0 until length()).map(read)

private fun <T> JSONArray.objects(read: (JSONObject) -> T): List<T> = map { read(getJSONObject(it)) }

fun parseChats(json: String, network: String): List<Chat> = JSONArray(json).objects {
    Chat(
        ChatKey(network, it.getString("id")),
        it.getString("name"),
        it.getString("preview"),
        it.getLong("lastActivityMS"),
        it.getBoolean("isGroup"),
        it.getBoolean("unread"),
        it.getBoolean("muted"),
        it.getBoolean("request"),
    )
}

fun parseMessages(json: String): List<Message> = JSONArray(json).objects {
    Message(
        it.getString("id"),
        it.getString("senderName"),
        it.getString("body"),
        it.getString("status"),
        it.getLong("timestampMS"),
        it.getBoolean("fromMe"),
        it.optJSONObject("media")?.let(::parseMedia),
    )
}

/** A kind this app does not know is a file: it can still be opened. */
private fun parseMedia(media: JSONObject) = Media(
    MediaKind.entries.firstOrNull { it.name.equals(media.getString("kind"), ignoreCase = true) } ?: MediaKind.FILE,
    media.getString("name"),
    media.getString("mime"),
    media.getLong("size"),
    media.getString("path"),
    media.optInt("width"),
    media.optInt("height"),
    media.optLong("durationMS"),
)

fun parsePeople(json: String): List<Person> = JSONArray(json).objects { Person(it.getString("id"), it.getString("name")) }

fun parseStep(json: String): Step = JSONObject(json).let { step ->
    Step(
        step.getString("type"),
        step.getString("instructions"),
        step.getString("url"),
        step.getString("userAgent"),
        step.getString("waitForURLPattern"),
        step.getJSONArray("cookies").objects {
            Cookie(it.getString("id"), it.getString("name"), it.getString("domain"), it.getBoolean("required"))
        },
        step.getJSONArray("fields").objects { field ->
            val options = field.getJSONArray("options")
            Field(field.getString("id"), field.getString("name"), options.map { options.getString(it) })
        },
        step.optString("display"),
        step.optString("displayData"),
    )
}

/** A chat or a message that a search found. A chat hit has no messageID. */
data class SearchHit(
    val key: ChatKey,
    val chatName: String,
    val isGroup: Boolean,
    val messageID: String,
    val text: String,
    val timestampMS: Long,
    val fromMe: Boolean,
) {
    val isChat get() = messageID.isEmpty()
}

fun parseHits(json: String, network: String): List<SearchHit> = JSONArray(json).objects {
    SearchHit(
        ChatKey(network, it.getString("chatID")),
        it.getString("chatName"),
        it.getBoolean("isGroup"),
        if (it.getString("kind") == "chat") "" else it.getString("messageID"),
        it.getString("text"),
        it.getLong("timestampMS"),
        it.getBoolean("fromMe"),
    )
}

/** What a scheduled message is doing. Anything but [Scheduled] waits for the owner. */
enum class ScheduleState { SCHEDULED, SENDING, LATE, FAILED, UNKNOWN }

/** A message written now to be sent later, to one chat of one network. */
data class ScheduledMessage(
    val key: ChatKey,
    val id: String,
    val body: String,
    val sendAtMS: Long,
    val state: ScheduleState,
    /** Why it waits, in the engine's words. */
    val detail: String = "",
)

fun parseScheduled(json: String, network: String): List<ScheduledMessage> = JSONArray(json).objects {
    ScheduledMessage(
        ChatKey(network, it.getString("chatID")),
        it.getString("id"),
        it.getString("body"),
        it.getLong("sendAtMS"),
        ScheduleState.entries.firstOrNull { s -> s.name.equals(it.getString("state"), ignoreCase = true) } ?: ScheduleState.FAILED,
        it.optString("detail"),
    )
}

/** What the owner pinned and snoozed, by chat. */
data class OrganiseState(val pinned: Set<ChatKey> = emptySet(), val snoozed: Map<ChatKey, Pair<Long, Boolean>> = emptyMap()) {
    /** The chat as the list shows it. */
    fun apply(chat: Chat): Chat {
        val snooze = snoozed[chat.key]
        return chat.copy(
            pinned = chat.key in pinned,
            snoozedUntilMS = snooze?.first ?: 0,
            woken = snooze?.second ?: false,
        )
    }
}

fun parseOrganise(json: String): OrganiseState = JSONObject(json).let { state ->
    val pinned = state.getJSONArray("pinned")
    val snoozed = state.getJSONArray("snoozed")
    OrganiseState(
        pinned = pinned.objects { ChatKey(it.getString("network"), it.getString("chatID")) }.toSet(),
        snoozed = snoozed.objects {
            ChatKey(it.getString("network"), it.getString("chatID")) to (it.getLong("untilMS") to it.getBoolean("woken"))
        }.toMap(),
    )
}

fun parseChatKeys(json: String): List<ChatKey> =
    JSONArray(json).objects { ChatKey(it.getString("network"), it.getString("chatID")) }
