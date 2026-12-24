package dev.polymatheiia.pigeon

import android.content.Context

/** SimpleX as a [Source]: one for each account. */
class SimplexSource(val session: SimplexSession, private val context: Context) : Source {
    override val network = session.slot
    override val label = Accounts.name(session.slot)
    override val groupNotice = ""
    override val maxFileBytes = 1L shl 30

    /** Where this source's events go (see [parseEvent]). */
    @Volatile var emit: (String) -> Unit = {}

    override fun chats(): List<Chat> = emptyList()
    override fun messages(chatID: String, beforeMS: Long, beforeID: String): List<Message> = emptyList()
    override fun loadOlder(chatID: String) = true
    override fun send(chatID: String, text: String): String = throw UnsupportedOperationException()
    override fun sendFile(
        chatID: String, path: String, kind: MediaKind, mime: String, name: String, width: Int, height: Int, durationMS: Long,
    ): String = throw UnsupportedOperationException()
    override fun retry(messageID: String): String = throw UnsupportedOperationException()
    override fun fetch(messageID: String): String = throw UnsupportedOperationException()
    override fun cancel(messageID: String) {}
    override fun touch(messageIDs: List<String>) {}
    override fun search(query: String): List<Person> = emptyList()
    override fun startChat(personID: String): String = throw UnsupportedOperationException()
    override fun createGroup(name: String, personIDs: List<String>): String = throw UnsupportedOperationException()
    override fun markRead(chatID: String) {}
    override fun acceptRequest(chatID: String) {}
    override fun deleteRequest(chatID: String) {}
    override fun state() = SourceState(stopped = session.state.stopped)
    override fun canStartChat() = session.state.phase == SxPhase.READY
    override fun reconnect() = session.startAgain()
    override fun startAgain() = session.startAgain()
    override fun close() = session.close()
}
