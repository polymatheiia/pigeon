package dev.quemachine.unifiedmessenger

import org.json.JSONArray

/** What differs between the networks one engine kind serves: what a group is, how big a file may be, how a voice message is encoded. */
data class EngineConfig(val groupNotice: String, val maxFileBytes: Long, val voice: VoiceFormat)

/**
 * A network that keeps its chats in an engine of its own (Messenger, WhatsApp, Instagram): every call goes to [api].
 * What differs between the networks is the network ID, the label and the [EngineConfig]. Logging in stays on the engine.
 */
class EngineSource(
    override val api: EngineApi,
    override val network: String,
    private val labelOf: () -> String,
    config: EngineConfig,
) : Source, EngineBacked {
    override val label: String get() = labelOf()
    override val voice = config.voice
    override val groupNotice = config.groupNotice
    override val maxFileBytes = config.maxFileBytes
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
    override fun markRead(chatID: String) = api.markRead(chatID)
    override fun profilePicture(chatID: String) = api.profilePicture(chatID)
    override fun acceptRequest(chatID: String) = api.acceptRequest(chatID)
    override fun deleteRequest(chatID: String) = api.deleteRequest(chatID)
    override fun state() = SourceState(api.halted(), api.reconnectable(), api.waitingUntil())
    override fun reconnect() = api.reconnect()

    companion object {
        /** Messenger's groups are not end-to-end encrypted. */
        val MESSENGER = EngineConfig("not end-to-end encrypted", 100_000_000L, VoiceFormat.M4A)

        fun messenger(api: EngineApi) = EngineSource(api, "messenger", { "Messenger" }, MESSENGER)
    }
}
