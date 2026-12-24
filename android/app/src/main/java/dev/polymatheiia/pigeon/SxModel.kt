package dev.polymatheiia.pigeon

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant

// The core's JSON as the app's types. Fields and kinds that are not known are passed over: the core adds them
// with every version.

/** The words the app puts in a thread itself, from its resources. */
data class SxWords(val unsupported: String, val codeChanged: String, val timerOff: String, val invited: String)

/** A contact's security code, and whether the owner marked it as compared. */
data class SxCode(val code: String, val verified: Boolean)

/** A chat of the core as the app keeps it. [id] is "@contact", "#group", or "!request" for a request with no contact yet. */
data class SxChat(
    val id: String,
    val name: String,
    val isGroup: Boolean,
    /** Waits for the owner's answer: a contact request, or an invitation to a group. */
    val request: Boolean = false,
    /** The core's number of the contact request, 0 for none. */
    val requestID: Long = 0,
    val muted: Boolean = false,
    /** A contact card the core comes with, which was never connected: not a chat. */
    val card: Boolean = false,
    val preview: String = "",
    val lastMS: Long = 0,
    val lastIncomingMS: Long = 0,
    val unread: Boolean = false,
    /** Why nothing can be written there now, "" when it can. */
    val closedWhy: String = "",
    /** Seconds after which a message disappears, 0 when messages stay. */
    val timerSeconds: Int = 0,
    val verified: Boolean = false,
    /** The picture as a data URI, "" for none. */
    val image: String = "",
    /** The preferences set for the contact, kept so that setting one leaves the others. */
    val preferences: String = "{}",
)

/** The key of the chat a chatInfo object stands for, null for what is not a chat here (notes, pending links). */
fun sxChatID(info: JSONObject): String? = when (info.optString("type")) {
    "direct" -> info.optJSONObject("contact")?.let { "@" + it.optLong("contactId") }
    "group" -> info.optJSONObject("groupInfo")?.let { "#" + it.optLong("groupId") }
    "contactRequest" -> info.optJSONObject("contactRequest")?.let { request ->
        if (request.has("contactId_")) "@" + request.optLong("contactId_") else "!" + request.optLong("contactRequestId")
    }
    else -> null
}

/** The chat of a chatInfo object, without what its messages say: [preview] and the rest stay as they were. */
fun sxChat(info: JSONObject, before: SxChat? = null): SxChat? {
    val id = sxChatID(info) ?: return null
    val base = before ?: SxChat(id, "", id.startsWith("#"))
    return when (info.optString("type")) {
        "direct" -> {
            val contact = info.getJSONObject("contact")
            val connection = contact.optJSONObject("activeConn")
            val requestID = contact.optLong("contactRequestId")
            val request = requestID != 0L && connection == null && base.request
            val profile = contact.optJSONObject("profile") ?: JSONObject()
            val timer = contact.optJSONObject("mergedPreferences")?.optJSONObject("timedMessages")
            val on = timer?.optJSONObject("enabled")?.let { it.optBoolean("forUser") && it.optBoolean("forContact") } == true
            base.copy(
                name = contact.optString("localDisplayName").ifEmpty { profile.optString("displayName") },
                request = request,
                requestID = requestID,
                muted = muted(contact),
                card = connection == null && requestID == 0L,
                closedWhy = when (contact.optString("contactStatus")) {
                    "deleted", "deletedByUser" -> "This contact was deleted."
                    else -> ""
                },
                timerSeconds = if (on) timer?.optJSONObject("userPreference")?.optJSONObject("preference")?.optInt("ttl") ?: 0 else 0,
                verified = connection?.has("connectionCode") == true,
                image = profile.optString("image"),
                preferences = contact.optJSONObject("userPreferences")?.toString() ?: "{}",
            )
        }
        "group" -> {
            val group = info.getJSONObject("groupInfo")
            val profile = group.optJSONObject("groupProfile") ?: JSONObject()
            val status = group.optJSONObject("membership")?.optString("memberStatus").orEmpty()
            val timer = group.optJSONObject("fullGroupPreferences")?.optJSONObject("timedMessages")
            base.copy(
                name = profile.optString("displayName").ifEmpty { group.optString("localDisplayName") },
                request = status == "invited",
                muted = muted(group),
                closedWhy = when (status) {
                    "removed" -> "You were removed from this group."
                    "left" -> "You left this group."
                    "deleted" -> "This group was deleted."
                    else -> ""
                },
                timerSeconds = if (timer?.optString("enable") == "on") timer.optInt("ttl") else 0,
                image = profile.optString("image"),
            )
        }
        else -> {
            val request = info.getJSONObject("contactRequest")
            val profile = request.optJSONObject("profile") ?: JSONObject()
            base.copy(
                name = request.optString("localDisplayName").ifEmpty { profile.optString("displayName") },
                request = true,
                requestID = request.optLong("contactRequestId"),
                image = profile.optString("image"),
            )
        }
    }
}

private fun muted(owner: JSONObject) = owner.optJSONObject("chatSettings")?.optString("enableNtfs").let { it != null && it != "all" }

/** A file of a message as the core has it. [path] is inside the core's files folder, "" while it is not there. */
data class SxFile(
    val id: Long,
    val name: String,
    val size: Long,
    val path: String,
    val key: String,
    val nonce: String,
    val status: String,
)

fun sxFile(item: JSONObject): SxFile? {
    val file = item.optJSONObject("file") ?: return null
    val source = file.optJSONObject("fileSource")
    val crypto = source?.optJSONObject("cryptoArgs")
    return SxFile(
        file.optLong("fileId"), file.optString("fileName"), file.optLong("fileSize"), source?.optString("filePath").orEmpty(),
        crypto?.optString("fileKey").orEmpty(), crypto?.optString("fileNonce").orEmpty(),
        file.optJSONObject("fileStatus")?.optString("type").orEmpty(),
    )
}

fun sxItemID(item: JSONObject): Long = item.optJSONObject("meta")?.optLong("itemId") ?: 0

fun sxTime(text: String): Long = runCatching { Instant.parse(text).toEpochMilli() }.getOrDefault(0L)

/** The kind of the message content, "" for a line the core wrote itself. */
fun sxMsgType(item: JSONObject): String =
    item.optJSONObject("content")?.optJSONObject("msgContent")?.optString("type").orEmpty()

private fun contentType(item: JSONObject) = item.optJSONObject("content")?.optString("type").orEmpty()

/** A message somebody else wrote, as opposed to the owner's or a line about the chat. */
fun sxIncoming(item: JSONObject): Boolean = contentType(item) == "rcvMsgContent"

fun sxCodeChanged(item: JSONObject): Boolean =
    item.optJSONObject("content")?.optJSONObject("rcvConnEvent")?.optString("type") == "verificationCodeReset"

/** The reactions the core takes. */
val SX_EMOJI = listOf("\uD83D\uDC4D", "\uD83D\uDC4E", "\uD83D\uDE00", "\uD83D\uDE02", "\uD83D\uDE22", "\u2764\uFE0F", "\uD83D\uDE80", "\u2705")

private fun status(item: JSONObject): String =
    when (item.optJSONObject("meta")?.optJSONObject("itemStatus")?.optString("type")) {
        "sndNew", "sndWarning" -> "pending"
        "sndSent" -> "sent"
        "sndRcvd" -> "delivered"
        "sndError", "sndErrorAuth" -> "failed"
        else -> ""
    }

/**
 * The item as a message of the chat, or null for what is not shown: the banner of a new chat, the core's notes about
 * encryption and features. [sender] is who wrote it in a group; [path] is where its file is kept for the screen.
 */
fun sxMessage(chatID: String, item: JSONObject, chatName: String, words: SxWords, path: (String, SxFile) -> String = { _, _ -> "" }): Message? {
    val meta = item.optJSONObject("meta") ?: return null
    val content = item.optJSONObject("content") ?: return null
    val id = "$chatID/${meta.optLong("itemId")}"
    val direction = item.optJSONObject("chatDir")
    val fromMe = direction?.optString("type").orEmpty().endsWith("Snd")
    val sender = when {
        fromMe -> ""
        else -> direction?.optJSONObject("groupMember")?.let(::sxMemberName) ?: chatName
    }
    val at = sxTime(meta.optString("itemTs"))
    fun line(body: String, notice: String = "sx-line") = Message(id, sender, body, "", at, fromMe, notice = notice)
    val type = content.optString("type")
    val deleted = type.endsWith("Deleted") && type.startsWith(if (fromMe) "snd" else "rcv") || type.endsWith("Moderated") ||
        type.endsWith("Blocked") || meta.has("itemDeleted")
    val msg = content.optJSONObject("msgContent")
    val call = if (type == "rcvCall" || type == "sndCall") content else null
    return when {
        deleted -> Message(id, sender, "", "", at, fromMe, unsent = true)
        type == "chatBanner" || type.endsWith("E2EEInfo") -> null
        sxCodeChanged(item) -> line(words.codeChanged, "key-changed")
        call != null -> Message(
            id, sender, "", "", at, fromMe,
            call = CallEntry(false, callState(call.optString("status")), call.optLong("duration") * 1000),
        )
        type.endsWith("ChatFeature") && content.optString("feature") != "timedMessages" -> null
        type.endsWith("GroupFeature") -> null
        type.endsWith("Invitation") && type.contains("Group") -> line(words.invited)
        msg != null -> {
            val file = sxFile(item)
            val kind = when (msg.optString("type")) {
                "image" -> MediaKind.PHOTO
                "video" -> MediaKind.VIDEO
                "voice" -> MediaKind.VOICE
                else -> MediaKind.FILE
            }
            val media = file?.let {
                Media(kind, it.name, sxMime(kind, it.name), it.size, path(id, it), durationMS = msg.optLong("duration") * 1000)
            }
            val known = msg.optString("type") in setOf("text", "link", "image", "video", "voice", "file", "report", "chat")
            val text = msg.optString("text")
            Message(
                id, sender, if (known) text else text.ifEmpty { words.unsupported }, status(item), at, fromMe, media,
                sxReactions(item), sxQuote(chatID, item, chatName), meta.optBoolean("itemEdited"),
                actions = Allowed(
                    react = !meta.has("itemDeleted"),
                    reply = true,
                    edit = fromMe && meta.optBoolean("editable"),
                    unsend = fromMe && meta.optBoolean("deletable"),
                    emoji = SX_EMOJI,
                ),
            )
        }
        else -> meta.optString("itemText").takeIf { it.isNotEmpty() }?.let { line(it) } ?: line(words.unsupported)
    }
}

private fun callState(status: String) = when (status) {
    "missed" -> CallState.MISSED
    "rejected" -> CallState.DECLINED
    "pending", "accepted", "negotiated", "progress" -> CallState.ONGOING
    else -> CallState.ENDED
}

fun sxMemberName(member: JSONObject): String =
    member.optString("localDisplayName").ifEmpty { member.optJSONObject("memberProfile")?.optString("displayName").orEmpty() }

/** What the list shows of a message with no words. */
fun sxMime(kind: MediaKind, name: String): String = when (kind) {
    MediaKind.PHOTO -> if (name.endsWith(".png", true)) "image/png" else if (name.endsWith(".gif", true)) "image/gif" else "image/jpeg"
    MediaKind.VIDEO -> "video/mp4"
    MediaKind.VOICE, MediaKind.AUDIO -> "audio/mp4"
    MediaKind.FILE -> android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
        ?: "application/octet-stream"
}

private fun sxReactions(item: JSONObject): List<Reaction> = (item.optJSONArray("reactions") ?: JSONArray()).let { list ->
    (0 until list.length()).mapNotNull { i ->
        val reaction = list.getJSONObject(i)
        val emoji = reaction.optJSONObject("reaction")?.optString("emoji").orEmpty()
        if (emoji.isEmpty()) null else Reaction(emoji, reaction.optInt("totalReacted"), reaction.optBoolean("userReacted"))
    }
}

private fun sxQuote(chatID: String, item: JSONObject, chatName: String): Quote? {
    val quoted = item.optJSONObject("quotedItem") ?: return null
    val number = quoted.optLong("itemId")
    val direction = quoted.optJSONObject("chatDir")
    val sender = direction?.optJSONObject("groupMember")?.let(::sxMemberName)
        ?: if (direction?.optString("type").orEmpty().endsWith("Snd")) "" else chatName
    return Quote(
        if (number == 0L) "" else "$chatID/$number", sender, quoted.optJSONObject("content")?.optString("text").orEmpty(),
        missing = number == 0L,
    )
}
