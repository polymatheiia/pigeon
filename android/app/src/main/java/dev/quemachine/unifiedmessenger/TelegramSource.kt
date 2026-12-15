package dev.quemachine.unifiedmessenger

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Telegram as a [Source]. The chat list is kept in memory from TDLib's updates, so [chats], [state] and the
 * events never wait for TDLib. Updates arrive on the session's thread and only change that memory; whatever
 * has to ask TDLib something (the chat list's pages, whether the owner ever wrote in a chat) runs on this
 * source's own threads, because a call made on the update thread would wait for an answer that thread delivers.
 */
class TelegramSource(
    first: TelegramSession,
    private val context: Context,
    /** Makes a fresh session for [restart]; without it the source cannot log in again once its session has ended. */
    private val newSession: (() -> TelegramSession)? = null,
    private val link: (chatID: String, isGroup: Boolean) -> Unit = { _, _ -> },
) : Source {
    /** The current session: [restart] replaces it, because an ended session is never reused. */
    @Volatile var session: TelegramSession = first
        private set

    override val network = "telegram"
    override val label = "Telegram"
    override val groupNotice = "not end-to-end encrypted: Telegram keeps group messages on its servers"
    override val maxFileBytes = 2_000_000_000L

    /** Where this source's events go (see [parseEvent]); set by whoever owns the source. */
    @Volatile var emit: (String) -> Unit = {}

    // Everything below up to `shown` is guarded by lock.
    private val lock = Any()
    private val chats = HashMap<Long, TgChat>()
    private val users = HashMap<Long, TgUser>()
    private val channels = HashSet<Long>()
    private val forums = HashSet<Long>()
    private val scopes = HashMap<String, TgScope>()
    private val wrote = HashSet<Long>()
    private val probed = HashSet<Long>()
    private val linked = HashSet<Long>()
    private var accepted: Set<Long> = readAccepted()
    private val afterwards = ArrayList<() -> Unit>()

    /** What [chats] returns. */
    private val shown = ConcurrentHashMap<Long, Chat>()

    // Threads of its own: one loads the chat list, one answers everything else.
    private val loader = Executors.newSingleThreadExecutor { task -> Thread(task, "telegram-source-load").apply { isDaemon = true } }
    private val helper = Executors.newSingleThreadExecutor { task -> Thread(task, "telegram-source-help").apply { isDaemon = true } }
    private val started = AtomicBoolean()
    private val closed = AtomicBoolean()

    @Volatile private var lastReason = first.stoppedReason()

    private val onAuth: (TgAuthState) -> Unit = { state ->
        if (state.auth == TgAuth.READY && started.compareAndSet(false, true)) loader.execute(::load)
        val reason = session.stoppedReason()
        if (reason != lastReason) {
            lastReason = reason
            announce("state", "", state.auth.name.lowercase())
        }
    }
    private val onUpdate: (JSONObject) -> Unit = { update -> locked { handle(update) } }

    init {
        session.onUpdate(onUpdate)
        session.listen(onAuth)
        // A session that was ready before this source existed.
        if (session.auth.auth == TgAuth.READY && started.compareAndSet(false, true)) loader.execute(::load)
    }

    // restart: begin
    /**
     * Replaces a session that has ended (or been closed) with a fresh one from the factory, so that the owner
     * can log in again, and forgets the chats of the old one. The old session is closed. Does nothing while
     * the session is still running, and cannot be called without a factory.
     */
    fun restart() {
        val make = checkNotNull(newSession) { "Telegram cannot start a new session here" }
        synchronized(restarting) {
            val old = session
            if (closed.get() || (old.auth.auth != TgAuth.ENDED && !old.isClosed)) return
            old.offUpdate(onUpdate)
            old.unlisten(onAuth)
            old.close()
            val fresh = make()
            locked {
                chats.clear()
                users.clear()
                channels.clear()
                forums.clear()
                scopes.clear()
                wrote.clear()
                probed.clear()
                shown.clear()
            }
            session = fresh
            started.set(false)
            fresh.onUpdate(onUpdate)
            fresh.listen(onAuth)
            lastReason = fresh.stoppedReason()
            if (fresh.auth.auth == TgAuth.READY && started.compareAndSet(false, true)) loader.execute(::load)
            announce("state", "", fresh.auth.auth.name.lowercase())
        }
    }

    private val restarting = Any()
    // restart: end

    /** Stops its threads and listening; the session is the owner's. */
    fun close() {
        if (!closed.compareAndSet(false, true)) return
        session.offUpdate(onUpdate)
        session.unlisten(onAuth)
        loader.shutdownNow()
        helper.shutdownNow()
    }

    /** True when the chat is a forum supergroup: readable here, but replies go to the official app. */
    fun isForum(chatID: String): Boolean = synchronized(lock) {
        val chat = chatID.toLongOrNull()?.let { chats[it] }
        chat != null && chat.kind == TgKind.SUPERGROUP && chat.peer in forums
    }

    override fun chats(): List<Chat> = shown.values.toList()

    override fun state() = SourceState(stopped = session.stoppedReason())

    override fun acceptRequest(chatID: String) {
        val id = chatID.toLongOrNull() ?: throw IllegalArgumentException("Not a Telegram chat")
        locked {
            if (id !in accepted) {
                val next = accepted + id
                writeAccepted(next)
                accepted = next
            }
            recompute(id)
        }
    }

    /** Deletes the chat on this phone only; the other person is not told. */
    override fun deleteRequest(chatID: String) {
        val id = chatID.toLongOrNull() ?: throw IllegalArgumentException("Not a Telegram chat")
        // A chat that is not a request is a conversation: its history is not deleted from here.
        if (shown[id]?.request != true) throw IllegalStateException("Not a request")
        session.td.call(obj("deleteChatHistory", "chat_id" to id, "remove_from_chat_list" to true, "revoke" to false))
        locked {
            chats[id]?.let { chats[id] = it.copy(mainOrder = 0) }
            recompute(id)
        }
    }

    /** Reading a request sends no receipt: the sender is not told it was seen. */
    override fun markRead(chatID: String) {
        val id = chatID.toLongOrNull()
        if (id != null && shown[id]?.request == true) return
        later("markRead")
    }

    override fun messages(chatID: String, beforeMS: Long, beforeID: String): List<Message> = later("messages")
    override fun loadOlder(chatID: String): Boolean = later("loadOlder")
    override fun send(chatID: String, text: String): String = later("send")
    override fun sendFile(
        chatID: String,
        path: String,
        kind: MediaKind,
        mime: String,
        name: String,
        width: Int,
        height: Int,
        durationMS: Long,
    ): String = later("sendFile")
    override fun retry(messageID: String): String = later("retry")
    override fun fetch(messageID: String): String = later("fetch")
    override fun cancel(messageID: String): Unit = later("cancel")
    override fun touch(messageIDs: List<String>): Unit = later("touch")
    override fun search(query: String): List<Person> = later("search")
    override fun startChat(personID: String): String = later("startChat")
    override fun createGroup(name: String, personIDs: List<String>): String = later("createGroup")
    override fun reconnect(): Unit = later("reconnect")

    private fun later(name: String): Nothing = throw UnsupportedOperationException("Telegram: $name comes in a later task")

    // The chat list's memory.

    /** Runs [block] holding the lock, then what it queued for after the lock (events, link calls). */
    private fun <T> locked(block: () -> T): T {
        val result: T
        val todo: List<() -> Unit>
        synchronized(lock) {
            result = block()
            todo = afterwards.toList()
            afterwards.clear()
        }
        for (task in todo) {
            try {
                task()
            } catch (e: Exception) {
                // A listener's failure is its own.
            }
        }
        return result
    }

    private fun handle(update: JSONObject) {
        when (update.optString("@type")) {
            "updateUser" -> update.optJSONObject("user")?.let { json ->
                val user = tgUser(json)
                users[user.id] = user
                recomputeWhere { it.kind == TgKind.PRIVATE && it.peer == user.id }
            }
            "updateSupergroup" -> update.optJSONObject("supergroup")?.let { json ->
                val id = json.optLong("id")
                if (json.optBoolean("is_channel")) channels.add(id) else channels.remove(id)
                if (json.optBoolean("is_forum")) forums.add(id) else forums.remove(id)
                recomputeWhere { (it.kind == TgKind.SUPERGROUP || it.kind == TgKind.CHANNEL) && it.peer == id }
            }
            "updateNewChat" -> update.optJSONObject("chat")?.let { json ->
                val chat = tgChat(json)
                chats[chat.id] = chat
                recompute(chat.id)
            }
            "updateChatLastMessage" -> change(update) {
                it.withLastMessage(update.optJSONObject("last_message")).copy(mainOrder = mainOrder(update.optJSONArray("positions")))
            }
            "updateChatPosition" -> change(update) {
                val position = update.optJSONObject("position")
                if (position?.optJSONObject("list")?.optString("@type") == "chatListMain") it.copy(mainOrder = position.optLong("order")) else it
            }
            "updateChatRemovedFromList" -> change(update) {
                if (update.optJSONObject("chat_list")?.optString("@type") == "chatListMain") it.copy(mainOrder = 0) else it
            }
            "updateChatReadInbox" -> change(update) { it.copy(unreadCount = update.optInt("unread_count")) }
            "updateChatIsMarkedAsUnread" -> change(update) { it.copy(markedUnread = update.optBoolean("is_marked_as_unread")) }
            "updateChatTitle" -> change(update) { it.copy(title = update.optString("title")) }
            "updateChatUnreadMentionCount", "updateMessageMentionRead" ->
                change(update) { it.copy(mentions = update.optInt("unread_mention_count")) }
            "updateChatNotificationSettings" ->
                change(update) { it.withSettings(update.optJSONObject("notification_settings") ?: JSONObject()) }
            "updateScopeNotificationSettings" -> {
                val scope = update.optJSONObject("scope")?.optString("@type").orEmpty()
                update.optJSONObject("notification_settings")?.let { scopes[scope] = tgScope(it) }
                recomputeWhere { true }
            }
            "updateNewMessage" -> update.optJSONObject("message")?.let { message ->
                // Something the owner wrote, from this phone or another one, means the chat is not a stranger's.
                if (message.optBoolean("is_outgoing")) {
                    val id = message.optLong("chat_id")
                    if (wrote.add(id)) recompute(id)
                }
            }
        }
    }

    /** Applies [edit] to the chat the update names, if it is known. */
    private fun change(update: JSONObject, edit: (TgChat) -> TgChat) {
        val id = update.optLong("chat_id")
        val chat = chats[id] ?: return
        chats[id] = edit(chat)
        recompute(id)
    }

    private fun recomputeWhere(match: (TgChat) -> Boolean) {
        for (chat in chats.values.filter(match)) recompute(chat.id)
    }

    /** Works out what [chats] shows for the chat, and says so (and links it) when that changed. */
    private fun recompute(id: Long) {
        val chat = chats[id]
        // Once the owner has written in a chat it is not a stranger's, whatever its newest message is.
        if (chat?.lastOutgoing == true) wrote.add(id)
        val next = chat?.let(::build)
        val before = shown[id]
        if (next == before) return
        if (next == null) shown.remove(id) else shown[id] = next
        if (next != null && chat != null) {
            if (before == null && id !in linked && !isSaved(chat)) {
                linked.add(id)
                afterwards += { help { link(id.toString(), next.isGroup) } }
            }
            if (next.request && id !in wrote && probed.add(id)) afterwards += { help { probe(id) } }
        }
        afterwards += { announce("chat", id.toString(), "") }
    }

    private fun isSaved(chat: TgChat) = chat.kind == TgKind.PRIVATE && chat.peer == session.myID

    /** The chat as the screens see it, or null when they do not. */
    private fun build(chat: TgChat): Chat? {
        if (chat.mainOrder == 0L) return null
        val me = session.myID
        val user = if (chat.kind == TgKind.PRIVATE) users[chat.peer] else null
        when (chat.kind) {
            // Who a private chat is with has to be known: a bot or the owner's own chat is told apart by it.
            TgKind.PRIVATE -> if (me == 0L || user == null || user.bot) return null
            TgKind.BASIC_GROUP -> {}
            TgKind.SUPERGROUP -> if (chat.peer in channels) return null
            else -> return null
        }
        val group = chat.kind != TgKind.PRIVATE
        val scope = scopes[if (group) GROUP_SCOPE else PRIVATE_SCOPE] ?: TgScope()
        val request = tgIsRequest(chat, user, me, chat.id in wrote || chat.lastOutgoing, chat.id in accepted)
        return Chat(
            ChatKey(network, chat.id.toString()),
            if (isSaved(chat)) "Saved Messages" else chat.title,
            chat.preview,
            chat.lastMS,
            isGroup = group,
            unread = tgUnread(chat),
            muted = tgMuted(chat, scope),
            request = request,
        )
    }

    private fun announce(type: String, chatID: String, status: String) {
        val event = JSONObject()
            .put("type", type)
            .put("network", network)
            .put("chatID", chatID)
            .put("messageID", "")
            .put("notify", false)
            .put("status", status)
        emit(event.toString())
    }

    private fun help(task: () -> Unit) {
        try {
            helper.execute {
                try {
                    task()
                } catch (e: Exception) {
                    // Nothing is logged: what failed may name someone.
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            // Closed.
        }
    }

    // Asking TDLib.

    /** After login: who the owner is, what is muted by default, then every page of the main chat list. */
    private fun load() {
        // A restart may replace the session meanwhile; this load belongs to the one it started with.
        val session = this.session
        try {
            if (session.myID == 0L) session.myID = session.td.call(obj("getMe")).optLong("id")
            for (scope in listOf(PRIVATE_SCOPE, GROUP_SCOPE)) {
                try {
                    val settings = session.td.call(obj("getScopeNotificationSettings", "scope" to obj(scope)))
                    locked { scopes[scope] = tgScope(settings) }
                } catch (e: TdError) {
                    // Nothing is muted by default until Telegram says so.
                }
            }
            locked { recomputeWhere { true } }
            // TDLib answers 404 when there is nothing more to load. Its updateNewChat updates arrive on the session's thread.
            repeat(MAX_PAGES) {
                try {
                    session.td.call(obj("loadChats", "chat_list" to obj("chatListMain"), "limit" to PAGE))
                } catch (e: TdError) {
                    if (e.code == 404) return
                    throw e
                }
            }
        } catch (e: Exception) {
            // Stopped: what TDLib has sent so far stands, and its later updates still arrive.
        }
    }

    /** Whether the owner ever wrote in the chat, from the newest messages TDLib has on the phone. */
    private fun probe(id: Long) {
        val session = this.session
        val found = try {
            session.td.call(
                obj("getChatHistory", "chat_id" to id, "from_message_id" to 0, "offset" to 0, "limit" to 100, "only_local" to true),
            ).optJSONArray("messages")
        } catch (e: Exception) {
            locked { probed.remove(id) }
            return
        }
        val outgoing = (0 until (found?.length() ?: 0)).any { found?.optJSONObject(it)?.optBoolean("is_outgoing") == true }
        if (outgoing) {
            locked {
                wrote.add(id)
                recompute(id)
            }
        }
    }

    // What the owner accepted.

    private val acceptedFile get() = File(session.dir, "accepted")

    private fun readAccepted(): Set<Long> = try {
        acceptedFile.takeIf { it.isFile }?.readLines()?.mapNotNull { it.trim().toLongOrNull() }?.toSet().orEmpty()
    } catch (e: Exception) {
        emptySet()
    }

    /** Written whole beside the file and moved over it, so a crash leaves the old list or the new one. */
    private fun writeAccepted(ids: Set<Long>) {
        session.dir.mkdirs()
        val temp = File(session.dir, "accepted.tmp")
        temp.writeText(ids.joinToString("") { "$it\n" })
        if (!temp.renameTo(acceptedFile)) {
            acceptedFile.delete()
            check(temp.renameTo(acceptedFile)) { "Could not save the accepted chats" }
        }
    }

    private companion object {
        const val PRIVATE_SCOPE = "notificationSettingsScopePrivateChats"
        const val GROUP_SCOPE = "notificationSettingsScopeGroupChats"
        const val PAGE = 100
        const val MAX_PAGES = 100_000
    }
}
