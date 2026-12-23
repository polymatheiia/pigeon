package dev.polymatheiia.pigeon

import org.json.JSONArray
import org.json.JSONObject

// TDLib JSON to the app's own terms. Pure: no state, no TDLib calls.

/** A Telegram message's id here: its number is only unique within its chat. */
fun tgMessageID(chat: Long, message: Long) = "$chat:$message"

/** The chat and message number of [id], or null when it is not one [tgMessageID] made. */
fun parseTgMessageID(id: String): Pair<Long, Long>? {
    val colon = id.lastIndexOf(':')
    if (colon <= 0) return null
    val chat = id.substring(0, colon).toLongOrNull() ?: return null
    val message = id.substring(colon + 1).toLongOrNull() ?: return null
    // "+1:2" and "01:2" read as numbers but are not ids this app made.
    return (chat to message).takeIf { tgMessageID(chat, message) == id }
}

enum class TgKind { PRIVATE, BASIC_GROUP, SUPERGROUP, CHANNEL, SECRET, OTHER }

/** What the chat list needs of a TDLib chat; peer is the user, basic group or supergroup id. */
data class TgChat(
    val id: Long,
    val kind: TgKind,
    val peer: Long,
    val title: String,
    val preview: String = "",
    val lastMS: Long = 0,
    val lastOutgoing: Boolean = false,
    /** The number of the chat's newest message, 0 when it has none. */
    val lastID: Long = 0,
    /** The position in the main chat list; 0 means it is not in it. */
    val mainOrder: Long = 0,
    val unreadCount: Int = 0,
    val markedUnread: Boolean = false,
    val mentions: Int = 0,
    val useDefaultMute: Boolean = true,
    val muteFor: Int = 0,
    val useDefaultNoMentions: Boolean = true,
    val noMentions: Boolean = false,
    /**
     * Messages that arrived live since TDLib last gave the chat's unread count. TDLib sends the new message and
     * the new count as two updates, in an order that is not promised; this makes the chat unread from the first.
     */
    val arrived: Int = 0,
    /** The newest incoming message the owner has read; what is not newer than it is not news. */
    val lastRead: Long = 0,
    /** The position in the archive; with no position in the main list it means the owner archived the chat. */
    val archiveOrder: Long = 0,
    /** When someone else last wrote in the chat, as far as it is known; 0 if never. */
    val lastIncomingMS: Long = 0,
    /** The reactions the chat takes: null means all, empty means none. */
    val reactions: List<String>? = null,
)

data class TgUser(val id: Long, val bot: Boolean, val contact: Boolean, val name: String = "", val phone: String = "")

/** What Telegram says for all chats of one kind (private, group). */
data class TgScope(val muteFor: Int = 0, val noMentions: Boolean = false)

fun tgUser(json: JSONObject) = TgUser(
    json.optLong("id"),
    json.optJSONObject("type")?.optString("@type") == "userTypeBot",
    json.optBoolean("is_contact"),
    listOf(json.optString("first_name"), json.optString("last_name")).filter { it.isNotBlank() }.joinToString(" "),
    json.optString("phone_number").filter { it.isDigit() }.let { if (it.isEmpty()) "" else "+$it" },
)

fun tgScope(json: JSONObject) = TgScope(json.optInt("mute_for"), json.optBoolean("disable_mention_notifications"))

/** The order of the chat in the main list, 0 when [positions] has none. */
fun mainOrder(positions: JSONArray?): Long = listOrder(positions, "chatListMain")

/** The order of the chat in the archive, 0 when [positions] has none. */
fun archiveOrder(positions: JSONArray?): Long = listOrder(positions, "chatListArchive")

private fun listOrder(positions: JSONArray?, list: String): Long {
    if (positions == null) return 0
    for (i in 0 until positions.length()) {
        val position = positions.optJSONObject(i) ?: continue
        if (position.optJSONObject("list")?.optString("@type") == list) return position.optLong("order")
    }
    return 0
}

fun tgChat(json: JSONObject): TgChat {
    val type = json.optJSONObject("type") ?: JSONObject()
    val (kind, peer) = when (type.optString("@type")) {
        "chatTypePrivate" -> TgKind.PRIVATE to type.optLong("user_id")
        "chatTypeBasicGroup" -> TgKind.BASIC_GROUP to type.optLong("basic_group_id")
        "chatTypeSupergroup" ->
            (if (type.optBoolean("is_channel")) TgKind.CHANNEL else TgKind.SUPERGROUP) to type.optLong("supergroup_id")
        "chatTypeSecret" -> TgKind.SECRET to type.optLong("user_id")
        else -> TgKind.OTHER to 0L
    }
    val settings = json.optJSONObject("notification_settings") ?: JSONObject()
    return TgChat(
        id = json.getLong("id"),
        kind = kind,
        peer = peer,
        title = json.optString("title"),
        mainOrder = mainOrder(json.optJSONArray("positions")),
        archiveOrder = archiveOrder(json.optJSONArray("positions")),
        unreadCount = json.optInt("unread_count"),
        markedUnread = json.optBoolean("is_marked_as_unread"),
        mentions = json.optInt("unread_mention_count"),
        lastRead = json.optLong("last_read_inbox_message_id"),
        reactions = tgAvailableReactions(json.optJSONObject("available_reactions")),
    ).withSettings(settings).withLastMessage(json.optJSONObject("last_message"))
}

fun TgChat.withSettings(settings: JSONObject) = copy(
    useDefaultMute = settings.optBoolean("use_default_mute_for", true),
    muteFor = settings.optInt("mute_for"),
    useDefaultNoMentions = settings.optBoolean("use_default_disable_mention_notifications", true),
    noMentions = settings.optBoolean("disable_mention_notifications"),
)

/** [message] is the chat's newest message, or null when it has none. */
fun TgChat.withLastMessage(message: JSONObject?) = if (message == null) {
    copy(preview = "", lastMS = 0, lastOutgoing = false, lastID = 0)
} else {
    val outgoing = message.optBoolean("is_outgoing")
    val at = message.optLong("date") * 1000
    copy(
        lastID = message.optLong("id"),
        preview = previewOf(message.optJSONObject("content"), outgoing),
        lastMS = at,
        lastOutgoing = outgoing,
        lastIncomingMS = if (outgoing) lastIncomingMS else maxOf(lastIncomingMS, at),
    )
}

/** Text as it is, anything else by its kind: the list never shows more than the owner would see in a notification. */
fun previewOf(content: JSONObject?, outgoing: Boolean = false): String = when (content?.optString("@type")) {
    "messageText" -> content.optJSONObject("text")?.optString("text").orEmpty()
    "messagePhoto" -> "Photo"
    "messageVideo" -> "Video"
    "messageVoiceNote" -> "Voice message"
    "messageVideoNote" -> "Video message"
    "messageExpiredPhoto" -> "Expired photo"
    "messageExpiredVideo" -> "Expired video"
    "messageExpiredVoiceNote" -> "Expired voice message"
    "messageExpiredVideoNote" -> "Expired video message"
    "messageAudio" -> "Audio"
    "messageDocument" -> "File"
    "messageSticker" -> "Sticker"
    "messageAnimation" -> "GIF"
    "messageCall", "messageGroupCall", "messageVideoChatStarted", "messageVideoChatEnded" ->
        tgCall(content, outgoing)?.let { CallLines.label(it, outgoing) } ?: "Message"
    else -> "Message"
}

/**
 * The call a message of the call kinds is, or null for any other content. [outgoing]: the owner placed it, so a call
 * nobody answered is cancelled, not missed. A scheduled video chat is not read (it is a message, not a call).
 */
fun tgCall(content: JSONObject?, outgoing: Boolean): CallEntry? {
    content ?: return null
    val seconds = content.optLong("duration")
    return when (content.optString("@type")) {
        "messageCall" -> CallEntry(
            content.optBoolean("is_video"),
            when (content.optJSONObject("discard_reason")?.optString("@type")) {
                "callDiscardReasonMissed" -> if (outgoing) CallState.CANCELLED else CallState.MISSED
                "callDiscardReasonDeclined" -> CallState.DECLINED
                else -> CallState.ENDED
            },
            seconds * 1000,
        )
        "messageGroupCall" -> CallEntry(
            content.optBoolean("is_video"),
            when {
                content.optBoolean("is_active") -> CallState.ONGOING
                content.optBoolean("was_missed") -> CallState.MISSED
                else -> CallState.ENDED
            },
            seconds * 1000,
            group = true,
        )
        "messageVideoChatStarted" -> CallEntry(false, CallState.ONGOING, group = true)
        "messageVideoChatEnded" -> CallEntry(false, CallState.ENDED, seconds * 1000, group = true)
        else -> null
    }
}

fun tgUnread(chat: TgChat) = chat.unreadCount > 0 || chat.markedUnread || chat.arrived > 0

/**
 * Muted by the chat's own setting, or by the scope's when the chat uses the default. A muted chat with an unread
 * mention is not muted, as long as mentions are not switched off: Telegram still notifies for those.
 */
fun tgMuted(chat: TgChat, scope: TgScope): Boolean {
    val mutedFor = if (chat.useDefaultMute) scope.muteFor else chat.muteFor
    if (mutedFor <= 0) return false
    val noMentions = if (chat.useDefaultNoMentions) scope.noMentions else chat.noMentions
    return !(chat.mentions > 0 && !noMentions)
}

/** Telegram's own account, which sends login codes and security notices. */
private const val TG_SERVICE_USER = 777000L

/**
 * A stranger's chat: a person who is no contact, not a bot, not Telegram itself, not the owner, whom the owner never
 * wrote to and whose chat the owner did not accept. [wrote] is whether an outgoing message is known.
 */
fun tgIsRequest(chat: TgChat, user: TgUser?, myID: Long, wrote: Boolean, accepted: Boolean): Boolean =
    chat.kind == TgKind.PRIVATE && user != null && !user.bot && user.id != TG_SERVICE_USER && user.id != myID &&
        !user.contact && !wrote && !accepted

/** The user whose message it is, or 0 when it is a chat's (an anonymous admin, a channel). */
fun tgSenderUser(message: JSONObject): Long =
    message.optJSONObject("sender_id")?.takeIf { it.optString("@type") == "messageSenderUser" }?.optLong("user_id") ?: 0L

/** The chat whose message it is when no user wrote it, or 0. */
fun tgSenderChat(message: JSONObject): Long =
    message.optJSONObject("sender_id")?.takeIf { it.optString("@type") == "messageSenderChat" }?.optLong("chat_id") ?: 0L

/** Incoming messages have no status; the owner's own are pending, failed or sent. */
fun tgStatus(message: JSONObject): String {
    if (!message.optBoolean("is_outgoing")) return ""
    return when (message.optJSONObject("sending_state")?.optString("@type")) {
        "messageSendingStatePending" -> "pending"
        "messageSendingStateFailed" -> "failed"
        else -> "sent"
    }
}

/** The file object of a message's content (a photo's largest size), or null when the content has none. */
fun tgContentFile(content: JSONObject?): JSONObject? = when (content?.optString("@type")) {
    "messagePhoto" -> largest(content.optJSONObject("photo"))?.optJSONObject("photo")
    "messageVideo" -> content.optJSONObject("video")?.optJSONObject("video")
    "messageVoiceNote" -> content.optJSONObject("voice_note")?.optJSONObject("voice")
    "messageAudio" -> content.optJSONObject("audio")?.optJSONObject("audio")
    "messageDocument" -> content.optJSONObject("document")?.optJSONObject("document")
    "messageAnimation" -> content.optJSONObject("animation")?.optJSONObject("animation")
    "messageSticker" -> content.optJSONObject("sticker")?.takeIf(::staticSticker)?.optJSONObject("sticker")
    else -> null
}

private fun staticSticker(sticker: JSONObject) = sticker.optJSONObject("format")?.optString("@type") == "stickerFormatWebp"

private fun largest(photo: JSONObject?): JSONObject? {
    val sizes = photo?.optJSONArray("sizes") ?: return null
    return (0 until sizes.length()).mapNotNull { sizes.optJSONObject(it) }
        .maxByOrNull { it.optInt("width").toLong() * it.optInt("height") }
}

/**
 * Whether the message is media that deletes itself after it was seen: once, by a timer, or in a secret chat. A text
 * with a timer is not: there is no file to keep, and Telegram takes the text away itself.
 */
fun tgDeletesItself(message: JSONObject): Boolean {
    val content = message.optJSONObject("content") ?: return false
    if (content.optBoolean("is_secret")) return true
    return message.optJSONObject("self_destruct_type") != null &&
        (tgContentFile(content) != null || content.optString("@type") == "messageVideoNote")
}

/**
 * The file this app may show and keep for the message, or null. Media that deletes itself is left to Telegram's own
 * app: a copy here would outlast its timer, and the sender would never learn that it was seen.
 */
fun tgFile(message: JSONObject): JSONObject? =
    if (tgDeletesItself(message)) null else tgContentFile(message.optJSONObject("content"))

/** What a message says in the thread and in a quote. */
fun tgWords(message: JSONObject): String {
    val content = message.optJSONObject("content")
    val outgoing = message.optBoolean("is_outgoing")
    return if (tgDeletesItself(message)) "${previewOf(content, outgoing)} that deletes itself. Open it in Telegram." else tgBody(content, outgoing)
}

/** The caption of a message that carries a file, or its text, or what kind of message it is. */
fun tgBody(content: JSONObject?, outgoing: Boolean = false): String = when (content?.optString("@type")) {
    "messagePhoto", "messageVideo", "messageVoiceNote", "messageAudio", "messageDocument", "messageAnimation" ->
        content.optJSONObject("caption")?.optString("text").orEmpty()
    "messageSticker" -> if (tgContentFile(content) != null) "" else previewOf(content, outgoing)
    else -> previewOf(content, outgoing)
}

/** A downloaded file's path, or "": TDLib's path is there from the start, but the file is not until it is complete. */
fun tgPath(file: JSONObject?): String {
    val local = file?.optJSONObject("local") ?: return ""
    return if (local.optBoolean("is_downloading_completed")) local.optString("path") else ""
}

/** The lasting name of a file, the same in every message and after a restart; "" for one that is not on the server yet. */
fun tgUnique(file: JSONObject?): String = file?.optJSONObject("remote")?.optString("unique_id").orEmpty()

fun tgSize(file: JSONObject?): Long = file?.let { maxOf(it.optLong("size"), it.optLong("expected_size")) } ?: 0L

/** The file a message carries, in the app's terms and without a path, or null for a message without one. */
fun tgMedia(content: JSONObject?): Media? {
    val file = tgContentFile(content) ?: return null
    val path = ""
    val size = tgSize(file)
    return when (content?.optString("@type")) {
        "messagePhoto" -> {
            val best = largest(content.optJSONObject("photo"))
            Media(MediaKind.PHOTO, "photo.jpg", "image/jpeg", size, path, best?.optInt("width") ?: 0, best?.optInt("height") ?: 0)
        }
        "messageVideo" -> content.optJSONObject("video")!!.let {
            Media(MediaKind.VIDEO, it.optString("file_name").ifEmpty { "video.mp4" }, it.optString("mime_type").ifEmpty { "video/mp4" }, size, path, it.optInt("width"), it.optInt("height"), it.optLong("duration") * 1000)
        }
        "messageVoiceNote" -> content.optJSONObject("voice_note")!!.let {
            val mime = it.optString("mime_type").ifEmpty { "audio/ogg" }
            Media(MediaKind.VOICE, "voice." + extensionOf(mime), mime, size, path, durationMS = it.optLong("duration") * 1000)
        }
        "messageAudio" -> content.optJSONObject("audio")!!.let {
            val mime = it.optString("mime_type").ifEmpty { "audio/mpeg" }
            Media(MediaKind.AUDIO, it.optString("file_name").ifEmpty { "audio." + extensionOf(mime) }, mime, size, path, durationMS = it.optLong("duration") * 1000)
        }
        "messageDocument" -> content.optJSONObject("document")!!.let {
            Media(MediaKind.FILE, it.optString("file_name").ifEmpty { "file" }, it.optString("mime_type").ifEmpty { "application/octet-stream" }, size, path)
        }
        "messageAnimation" -> content.optJSONObject("animation")!!.let {
            Media(MediaKind.VIDEO, it.optString("file_name").ifEmpty { "animation.mp4" }, it.optString("mime_type").ifEmpty { "video/mp4" }, size, path, it.optInt("width"), it.optInt("height"), it.optLong("duration") * 1000)
        }
        "messageSticker" -> content.optJSONObject("sticker")!!.let {
            Media(MediaKind.PHOTO, "sticker.webp", "image/webp", size, path, it.optInt("width"), it.optInt("height"))
        }
        else -> null
    }
}

private fun extensionOf(mime: String) = when (mime.lowercase()) {
    "audio/ogg", "audio/opus" -> "ogg"
    "audio/mpeg", "audio/mp3" -> "mp3"
    "audio/mp4", "audio/aac", "audio/x-m4a" -> "m4a"
    else -> "bin"
}

/** The emoji a chat takes as reactions: null for all of them, empty for none. Custom ones cannot be offered. */
fun tgAvailableReactions(available: JSONObject?): List<String>? {
    if (available?.optString("@type") != "chatAvailableReactionsSome") return null
    val list = available.optJSONArray("reactions") ?: return emptyList()
    return (0 until list.length()).mapNotNull { list.optJSONObject(it) }
        .filter { it.optString("@type") == "reactionTypeEmoji" }.map { it.optString("emoji") }
}

/** What stands for a reaction this app cannot draw: its count is still shown. */
const val TG_PLACEHOLDER_REACTION = "\u25FB"

/**
 * The reactions to a message. [names] says who the users are; those it does not know are counted all the same.
 * A custom or paid reaction is a plain placeholder with its count.
 */
fun tgReactions(message: JSONObject, names: (Long) -> String = { "" }): List<Reaction> {
    val list = message.optJSONObject("interaction_info")?.optJSONArray("reactions") ?: return emptyList()
    val found = LinkedHashMap<String, Reaction>()
    for (i in 0 until list.length()) {
        val reaction = list.optJSONObject(i) ?: continue
        val type = reaction.optJSONObject("type")
        val emoji = if (type?.optString("@type") == "reactionTypeEmoji") type.optString("emoji") else TG_PLACEHOLDER_REACTION
        val who = reaction.optJSONArray("recent_sender_ids")?.let { ids ->
            (0 until ids.length()).mapNotNull { ids.optJSONObject(it) }
                .filter { it.optString("@type") == "messageSenderUser" }.map { names(it.optLong("user_id")) }
        }.orEmpty().filter { it.isNotEmpty() }
        val before = found[emoji]
        found[emoji] = Reaction(
            emoji,
            (before?.count ?: 0) + reaction.optInt("total_count"),
            (before?.mine ?: false) || reaction.optBoolean("is_chosen"),
            (before?.names ?: emptyList()) + who,
        )
    }
    return found.values.filter { it.count > 0 }
}

/** The message this one replies to in its own chat, or 0. */
fun tgReplyTarget(message: JSONObject): Long {
    val reply = message.optJSONObject("reply_to") ?: return 0
    if (reply.optString("@type") != "messageReplyToMessage") return 0
    val chat = reply.optLong("chat_id")
    return if (chat == 0L || chat == message.optLong("chat_id")) reply.optLong("message_id") else 0
}

/** What can be done with a message now. [reactions] is the chat's ([TgChat.reactions]). */
fun tgAllowed(message: JSONObject, reactions: List<String>?): Allowed {
    val sent = tgStatus(message).let { it == "" || it == "sent" }
    if (!sent) return Allowed()
    val mine = message.optBoolean("is_outgoing")
    val text = message.optJSONObject("content")?.optString("@type") == "messageText"
    return Allowed(
        react = reactions == null || reactions.isNotEmpty(),
        reply = true,
        edit = mine && text && message.optBoolean("can_be_edited"),
        unsend = mine && message.optBoolean("can_be_deleted_for_all_users"),
        emoji = reactions.orEmpty(),
    )
}

fun tgMessage(
    message: JSONObject,
    senderName: String,
    quote: Quote? = null,
    reactions: List<String>? = null,
    names: (Long) -> String = { "" },
): Message = Message(
    id = tgMessageID(message.optLong("chat_id"), message.optLong("id")),
    senderName = senderName,
    body = tgWords(message),
    status = tgStatus(message),
    timestampMS = message.optLong("date") * 1000,
    fromMe = message.optBoolean("is_outgoing"),
    media = if (tgDeletesItself(message)) null else tgMedia(message.optJSONObject("content")),
    reactions = tgReactions(message, names),
    replyTo = quote,
    edited = message.optInt("edit_date") > 0,
    actions = tgAllowed(message, reactions),
    call = tgCall(message.optJSONObject("content"), message.optBoolean("is_outgoing")),
)
