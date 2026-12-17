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
    /** Kept out of the network's main list: out of the inbox row, but in the person's thread. */
    val archived: Boolean = false,
    /** The contact's number as "+" and digits, "" where the network gives none. */
    val phone: String = "",
    /** When they last wrote in the chat, 0 if never or unknown. */
    val lastIncomingMS: Long = 0,
)

/** One line of the inbox: a person with all their chats, or a group or a chat nobody linked (personID 0). */
data class PersonRow(
    val personID: Long,
    val name: String,
    val preview: String,
    val lastActivityMS: Long,
    val unread: Boolean,
    /** Every network of the row is muted. One that is not still notifies. */
    val muted: Boolean,
    val request: Boolean,
    /** The chat whose picture the row shows. */
    val picture: ChatKey,
    /** All the person's chats, newest first, archived ones too. */
    val members: List<Chat>,
) {
    /** The chats the row stands for in the inbox. */
    val shown get() = members.filter { !it.archived }

    /** The chat a tap opens when the row is not a person's thread. */
    val primary get() = shown.firstOrNull() ?: members.first()
    val isGroup get() = members.size == 1 && members[0].isGroup
}

/** Two chats of different people that may be one person. */
data class Suggestion(val reason: String, val a: Chat, val b: Chat, val personA: Long, val personB: Long)

/** Where a reply to a person may go. default is null when no chat takes one. */
data class ReplyTargets(val default: ChatKey?, val choices: List<Chat>)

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
    /** The chat it is in, set in a person's merged thread. */
    val chat: ChatKey? = null,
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

private fun JSONObject.member(network: String, id: String) = Chat(
    ChatKey(network, id),
    getString("name"),
    optString("preview"),
    optLong("lastActivityMS"),
    optBoolean("isGroup"),
    optBoolean("unread"),
    optBoolean("muted"),
    optBoolean("request"),
    optBoolean("archived"),
    optString("phone"),
    optLong("lastIncomingMS"),
)

private fun parseMember(it: JSONObject) = it.member(it.getString("network"), it.getString("chatID"))

fun parsePeopleRows(json: String): List<PersonRow> = JSONArray(json).objects {
    val members = it.getJSONArray("members").objects(::parseMember)
    val picture = it.getJSONObject("picture")
    PersonRow(
        it.getLong("personID"),
        it.getString("name"),
        it.getString("preview"),
        it.getLong("lastActivityMS"),
        it.getBoolean("unread"),
        it.getBoolean("muted"),
        it.getBoolean("request"),
        ChatKey(picture.getString("Network"), picture.getString("ChatID")),
        members,
    )
}

fun parseSuggestions(json: String): List<Suggestion> = JSONArray(json).objects {
    Suggestion(
        it.getString("reason"),
        parseMember(it.getJSONObject("a")),
        parseMember(it.getJSONObject("b")),
        it.getLong("personA"),
        it.getLong("personB"),
    )
}

fun parseReplyTargets(json: String): ReplyTargets = JSONObject(json).let {
    val default = it.getJSONObject("default")
    ReplyTargets(
        default.optString("Network").takeIf { network -> network.isNotEmpty() }?.let { network -> ChatKey(network, default.getString("ChatID")) },
        it.getJSONArray("choices").objects(::parseMember),
    )
}

/** What the engine is told of a chat that is not Messenger's. */
fun Chat.toMemberJSON(): JSONObject = JSONObject()
    .put("network", key.network).put("chatID", key.id).put("name", name).put("preview", preview)
    .put("lastActivityMS", lastActivityMS).put("unread", unread).put("muted", muted).put("request", request)
    .put("isGroup", isGroup).put("archived", archived).put("phone", phone).put("lastIncomingMS", lastIncomingMS)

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
