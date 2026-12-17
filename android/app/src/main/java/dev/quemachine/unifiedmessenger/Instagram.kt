package dev.quemachine.unifiedmessenger

import android.content.Context
import dev.quemachine.unifiedmessenger.mobile.Listener
import dev.quemachine.unifiedmessenger.mobile.Mobile
import org.json.JSONArray
import java.io.File

/** The one Instagram account. It is added once, and then its engine opens at start. */
object InstagramAccount {
    const val NETWORK = "instagram"
    private const val MARKER = "added"

    fun dir(context: Context) = File(context.filesDir, NETWORK)

    fun added(context: Context) = File(dir(context), MARKER).exists()

    /** Adds the account. It does nothing for one already added. */
    fun add(context: Context) {
        File(dir(context).apply { mkdirs() }, MARKER).createNewFile()
    }
}

/** A source that has an engine of its own, which logging in stays on. */
interface EngineBacked {
    val api: EngineApi
}

/** Instagram: direct messages, one to one and in groups. Logging in stays on the account's engine. */
class InstagramSource(override val api: EngineApi) : Source, EngineBacked {
    override val network = InstagramAccount.NETWORK
    override val label = "Instagram"
    override val voice = VoiceFormat.M4A
    override fun chats() = parseChats(api.chats(), network)
    override fun messages(chatID: String, beforeMS: Long, beforeID: String) = parseMessages(api.messages(chatID, beforeMS, beforeID))
    override fun loadOlder(chatID: String) = api.loadOlder(chatID)
    override fun send(chatID: String, text: String) = api.send(chatID, text)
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

    // Instagram's chats are not end-to-end encrypted, groups included.
    override val groupNotice = "not end-to-end encrypted"

    // What the connector's web session sends: a file over this is refused before it is copied.
    override val maxFileBytes = 25_000_000L
    override fun markRead(chatID: String) = api.markRead(chatID)
    override fun profilePicture(chatID: String) = api.profilePicture(chatID)
    override fun acceptRequest(chatID: String) = api.acceptRequest(chatID)
    override fun deleteRequest(chatID: String) = api.deleteRequest(chatID)
    override fun state() = SourceState(api.halted(), api.reconnectable(), api.waitingUntil())
    override fun reconnect() = api.reconnect()
}

/** The account's engine, with its own directory and database key. */
fun openInstagramEngine(context: Context, listener: (String) -> Unit): EngineApi {
    val dir = InstagramAccount.dir(context).apply { mkdirs() }
    val key = DatabaseKey.load(File(context.filesDir, "${InstagramAccount.NETWORK}.key"), File(dir, "um.db"))
    try {
        return RealEngine(Mobile.openInstagram(dir.absolutePath, key, Listener { listener(it) }))
    } finally {
        key.fill(0)
    }
}

/** The source of the account, once it was added. Nothing opens for an account that was not. */
fun instagramSources(context: Context): List<((String) -> Unit) -> Source> =
    if (InstagramAccount.added(context)) listOf(Engine.instagramFactory(context)) else emptyList()

private val LINK = Regex("""https?://[^\s<>"'\])]+""", RegexOption.IGNORE_CASE)

/**
 * The first link in a message that is to a page of instagram.com (www or not, http or https), or null. A shared post
 * or reel is text with such a link. Nothing else is taken for one: not another site whose name starts the same, nor a
 * link of another kind.
 */
fun instagramLink(body: String): String? = LINK.findAll(body).map { it.value.trimEnd('.', ',', ';', ':', '!', '?') }.firstOrNull { link ->
    val uri = android.net.Uri.parse(link)
    val host = uri.host?.lowercase()?.trimEnd('.')
    uri.userInfo == null && (host == "instagram.com" || host == "www.instagram.com")
}
