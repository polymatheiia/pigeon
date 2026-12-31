package dev.polymatheiia.pigeon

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
    /** Pinned rows stay at the top. Filled in by [Organise], never by a source. */
    val pinned: Boolean = false,
    /** When the snooze ends, 0 if the chat is not snoozed. */
    val snoozedUntilMS: Long = 0,
    /** The snooze ended: the row sits at the top until the thread is opened. */
    val woken: Boolean = false,
    /** End-to-end encrypted: the network cannot read it. False also where the engine does not know. */
    val encrypted: Boolean = false,
    /** Whether it is encrypted is not known yet, so nothing is said about it. Only Matrix has this. */
    val encryptionUnknown: Boolean = false,
) {
    /** Put off: out of All and Unread, and silent. */
    val snoozed get() = snoozedUntilMS > 0 && !woken
}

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
    /** Pinned in any chat of the person. */
    val pinned get() = members.any { it.pinned }

    /** Every chat the row stands for is put off: out of All and Unread, and silent. */
    val snoozed get() = shown.isNotEmpty() && shown.all { it.snoozed }

    /** A snooze of one of the chats ended: the row sits at the top until the thread is opened. */
    val woken get() = members.any { it.woken }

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
    /** A call that rings and the network lets the app turn down. */
    val decline: Boolean = false,
    /** It can be removed from this phone, which is where it is kept. */
    val delete: Boolean = false,
)

/** How a call stands. A group call that is on, and a call that rings and is not known to be over, are [ONGOING]. */
enum class CallState { ONGOING, ENDED, MISSED, DECLINED, CANCELLED }

/** A call in a thread. [durationMS] is 0 where the call has no length or none is known. */
data class CallEntry(val video: Boolean, val state: CallState, val durationMS: Long = 0, val group: Boolean = false)

/** The words of a call entry, as plain data. */
object CallLines {
    fun label(call: CallEntry, fromMe: Boolean): String {
        val kind = (if (call.group) "group " else "") + (if (call.video) "video call" else "voice call")
        val plain = kind.replaceFirstChar { it.uppercase() }
        return when (call.state) {
            CallState.MISSED -> "Missed $kind"
            CallState.DECLINED -> "Declined $kind"
            CallState.CANCELLED -> "Cancelled $kind"
            CallState.ONGOING -> if (call.group) "$plain started" else if (fromMe) plain else "Incoming $kind"
            CallState.ENDED -> {
                val head = if (call.group) plain else (if (fromMe) "Outgoing " else "Incoming ") + kind
                if (call.durationMS > 0) "$head, ${length(call.durationMS)}" else head
            }
        }
    }

    /** "1:05", or "1:02:03" from an hour on. */
    fun length(ms: Long): String {
        val seconds = ms / 1000
        return if (seconds >= 3600) "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60) else "%d:%02d".format(seconds / 60, seconds % 60)
    }
}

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
    /** The chat it is in, set in a person's merged thread. */
    val chat: ChatKey? = null,
    /** Set when the message is a call in the thread: its words are drawn from this, not from [body]. */
    val call: CallEntry? = null,
    /** Set on a line the app itself put in the thread, such as "key-changed": nobody wrote it and nothing answers it. */
    val notice: String = "",
    /** The network cannot vouch for the device that sent it. */
    val unverified: Boolean = false,
)

/**
 * One message among all of the process. A message ID means something only on its own account: two accounts of one
 * network number theirs alike, so whatever outlives a chat keeps both.
 */
data class MessageRef(val network: String, val id: String)

/** One message among those of a thread: in a person's thread two chats may use one ID. */
val Message.inThread: Pair<ChatKey?, String> get() = chat to id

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
        encrypted = it.optBoolean("encrypted"),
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
    encrypted = optBoolean("encrypted"),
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
        ChatKey(picture.getString("network"), picture.getString("chatID")),
        members,
    )
}

/**
 * Who a folder takes in besides the people added by hand. Every rule that is set must hold. [excludeMuted] is
 * not a way in: it keeps people whose chats are all muted out of the folder however they came.
 */
data class FolderRules(
    val networks: List<String> = emptyList(),
    val groupsOnly: Boolean = false,
    val unreadOnly: Boolean = false,
    val requests: Boolean = false,
    val excludeMuted: Boolean = false,
) {
    fun toJSON(): String = JSONObject().put("networks", JSONArray(networks)).put("groupsOnly", groupsOnly)
        .put("unreadOnly", unreadOnly).put("requests", requests).put("excludeMuted", excludeMuted).toString()
}

/**
 * A folder as a tab shows it. [unread] counts the people with something unread who are not snoozed, not a
 * message request and not muted; [mutedUnread] those who are muted. [people] is everyone the folder lists.
 */
data class Folder(
    val id: Long,
    val name: String,
    val icon: String,
    val position: Int,
    val rules: FolderRules,
    val people: Int,
    val unread: Int,
    val mutedUnread: Int,
)

fun parseFolders(json: String): List<Folder> = JSONArray(json).objects {
    val rules = it.getJSONObject("rules")
    Folder(
        it.getLong("id"),
        it.getString("name"),
        it.getString("icon"),
        it.getInt("position"),
        FolderRules(
            rules.getJSONArray("networks").map { i -> rules.getJSONArray("networks").getString(i) },
            rules.getBoolean("groupsOnly"),
            rules.getBoolean("unreadOnly"),
            rules.getBoolean("requests"),
            rules.getBoolean("excludeMuted"),
        ),
        it.getInt("people"),
        it.getInt("unread"),
        it.getInt("mutedUnread"),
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
        default.optString("network").takeIf { network -> network.isNotEmpty() }?.let { network -> ChatKey(network, default.getString("chatID")) },
        it.getJSONArray("choices").objects(::parseMember),
    )
}

/** What the engine is told of a chat that is not Messenger's. */
fun Chat.toMemberJSON(): JSONObject = JSONObject()
    .put("network", key.network).put("chatID", key.id).put("name", name).put("preview", preview)
    .put("lastActivityMS", lastActivityMS).put("unread", unread).put("muted", muted).put("request", request)
    .put("isGroup", isGroup).put("archived", archived).put("phone", phone).put("lastIncomingMS", lastIncomingMS)
    .put("encrypted", encrypted)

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
        call = it.optJSONObject("call")?.let(::parseCall),
        notice = it.optString("notice"),
    )
}

/** The engine writes only the marks that are set. */
private fun parseCall(call: JSONObject) = CallEntry(
    call.optBoolean("video"),
    when {
        call.optBoolean("declined") -> CallState.DECLINED
        call.optBoolean("missed") -> CallState.MISSED
        call.optBoolean("incoming") -> CallState.ONGOING
        else -> CallState.ENDED
    },
    call.optLong("durationMS"),
)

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
    actions.optBoolean("decline"),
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
) {
    /** Put back from a backup: the engine holds it as late until the owner has looked at it. */
    val restored get() = state == ScheduleState.LATE && detail.startsWith(RESTORED)
}

/** How the engine begins the detail of a scheduled message that came back from a backup. */
const val RESTORED = "restored: "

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
