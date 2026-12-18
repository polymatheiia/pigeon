package dev.quemachine.unifiedmessenger

import android.content.Context
import dev.quemachine.unifiedmessenger.mobile.Listener
import dev.quemachine.unifiedmessenger.mobile.Mobile
import org.json.JSONArray
import java.io.File

/** The two slots. A slot is added once its marker file exists, and then its engine opens at start. */
object WhatsAppAccounts {
    val slots = listOf("whatsapp1", "whatsapp2")

    private const val MARKER = "added"

    fun dir(context: Context, slot: String) = File(context.filesDir, slot)

    fun added(context: Context): List<String> =
        slots.filter { File(dir(context, it), MARKER).exists() }

    /** Adds the slot. It does nothing for one already added, and for one that is no slot. */
    fun add(context: Context, slot: String) {
        require(slot in slots) { "unknown WhatsApp account" }
        val dir = dir(context, slot).apply { mkdirs() }
        File(dir, MARKER).createNewFile()
    }

    /** The label of a slot before anyone is linked: "WhatsApp 1". */
    fun name(slot: String) = "WhatsApp ${slots.indexOf(slot) + 1}"
}

/** One WhatsApp account, which has an engine of its own. Linking it stays on the engine, as Messenger's does. */
class WhatsAppSource(
    val slot: String,
    /** The account's engine: linking it is done on the engine itself, as Messenger's is. */
    override val api: EngineApi,
    private val labelOf: (() -> String)? = null,
) : Source, EngineBacked {
    override val network = slot

    /** "WhatsApp 1", and the number once the account is linked. */
    override val label: String
        get() = labelOf?.invoke() ?: WhatsAppAccounts.name(slot).let { name ->
            val number = runCatching { api.accountName() }.getOrDefault("")
            if (number.isEmpty()) name else "$name $number"
        }
    override val voice = VoiceFormat.OGG_OPUS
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

    // WhatsApp's groups are end-to-end encrypted, like its other chats.
    override val groupNotice = ""
    override val maxFileBytes = 100_000_000L
    override fun markRead(chatID: String) = api.markRead(chatID)
    override fun profilePicture(chatID: String) = api.profilePicture(chatID)
    override fun acceptRequest(chatID: String) = api.acceptRequest(chatID)
    override fun deleteRequest(chatID: String) = api.deleteRequest(chatID)
    override fun state() = SourceState(api.halted(), api.reconnectable(), api.waitingUntil())
    override fun reconnect() = api.reconnect()
}

/** One engine per account, each with its own directory and database key. */
fun openWhatsAppEngine(context: Context, slot: String, listener: (String) -> Unit): EngineApi {
    val dir = WhatsAppAccounts.dir(context, slot).apply { mkdirs() }
    val key = DatabaseKey.load(File(context.filesDir, "$slot.key"), File(dir, "um.db"))
    try {
        return RealEngine(Mobile.openWhatsApp(dir.absolutePath, key, slot, Listener { listener(it) }))
    } finally {
        key.fill(0)
    }
}

/** A source for each added account. Nothing opens for a slot that was not added. */
fun whatsAppSources(context: Context): List<((String) -> Unit) -> Source> =
    WhatsAppAccounts.added(context).map { slot -> Engine.whatsAppFactory(context, slot) }
