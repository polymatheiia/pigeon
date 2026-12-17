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
)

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

/** The people who reacted to a message with one emoji. [names] may be shorter than [count]. */
data class Reaction(val emoji: String, val count: Int, val mine: Boolean, val names: List<String> = emptyList())

/** What a reply points at. The text is the original's text now, never a copy. */
data class Quote(
    val messageID: String,
    val senderName: String = "",
    val body: String = "",
    /** The original was taken back. */
    val unsent: Boolean = false,
    /** The original is not on this phone. */
    val missing: Boolean = false,
)

/** What the network allows on a message now. [emoji] are the only reactions the chat takes; empty means any. */
data class Allowed(
    val react: Boolean = false,
    val reply: Boolean = false,
    val edit: Boolean = false,
    val unsend: Boolean = false,
    val emoji: List<String> = emptyList(),
)

data class Message(
    val id: String,
    val senderName: String,
    val body: String,
    val status: String,
    val timestampMS: Long,
    val fromMe: Boolean,
    val media: Media? = null,
    val reactions: List<Reaction> = emptyList(),
    val replyTo: Quote? = null,
    val edited: Boolean = false,
    /** The text is gone and only a line says so. */
    val unsent: Boolean = false,
    val actions: Allowed = Allowed(),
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
        it.optJSONArray("reactions")?.objects(::parseReaction).orEmpty(),
        it.optJSONObject("replyTo")?.let(::parseQuote),
        it.optBoolean("edited"),
        it.optBoolean("unsent"),
        it.optJSONObject("actions")?.let(::parseAllowed) ?: Allowed(),
    )
}

private fun parseReaction(reaction: JSONObject) = Reaction(
    reaction.getString("emoji"),
    reaction.getInt("count"),
    reaction.optBoolean("mine"),
    reaction.optJSONArray("names")?.let { names -> names.map { names.getString(it) } }.orEmpty(),
)

private fun parseQuote(quote: JSONObject) = Quote(
    quote.getString("messageID"),
    quote.optString("senderName"),
    quote.optString("body"),
    quote.optBoolean("unsent"),
    quote.optBoolean("missing"),
)

private fun parseAllowed(actions: JSONObject) = Allowed(
    actions.optBoolean("react"),
    actions.optBoolean("reply"),
    actions.optBoolean("edit"),
    actions.optBoolean("unsend"),
    actions.optJSONArray("emoji")?.let { emoji -> emoji.map { emoji.getString(it) } }.orEmpty(),
)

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
