package dev.quemachine.unifiedmessenger

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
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
    /** How long a send waits for Telegram's answer before it says the message is still pending. */
    private val sendWaitMS: Long = 15_000,
    private val link: (chatID: String, isGroup: Boolean) -> Unit = { _, _ -> },
) : Source {
    /** The current session: [restart] replaces it, because an ended session is never reused. */
    @Volatile var session: TelegramSession = first
        private set

    override val network = "telegram"
    override val label = "Telegram"
    override val groupNotice = "not end-to-end encrypted: Telegram keeps group messages on its servers"
    override val requestDeleteNote = "It is deleted from this phone only. The sender is not told."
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
    /** Chats that Telegram says hold scheduled messages. */
    private val withScheduled = HashSet<Long>()
    private var accepted: Set<Long> = readAccepted()
    private val afterwards = ArrayList<() -> Unit>()
    private val opened = HashSet<Long>()
    private val fetched = HashSet<Long>()
    private val oldest = HashMap<Long, Long>()
    private val retrying = HashSet<String>()
    private val outbox = HashMap<String, File>()
    /** Chats the owner started here: listed before they have a message, which TDLib does not list. */
    private val begun = HashSet<Long>()
    /** Messages known to be gone for good, so that a reply to one says "unsent" and not "not loaded". Bounded. */
    private val gone = object : LinkedHashSet<String>() {
        override fun add(element: String): Boolean {
            val added = super.add(element)
            if (size > MAX_GONE_KEPT) remove(first())
            return added
        }
    }

    /** Who reacted with what to a message, as last reported, to tell a new reaction from one already known. Bounded. */
    private val reactionsSeen = object : LinkedHashMap<String, Set<String>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Set<String>>?) = size > MAX_GONE_KEPT
    }
    private val waiters = HashMap<String, CompletableFuture<TgSent>>()
    private val outcomes = object : LinkedHashMap<String, TgSent>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TgSent>?) = size > MAX_OUTCOMES
    }
    private var foreground = false
    private val downloads = HashMap<Int, Download>()
    private val downloading = HashMap<String, Int>()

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
            announce("state", "", "", state.auth.name.lowercase())
        }
    }
    private val onUpdate: (JSONObject) -> Unit = { update -> locked { handle(update) } }

    init {
        session.onUpdate(onUpdate)
        session.listen(onAuth)
        help { sweepOutbox() }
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
                begun.clear()
                opened.clear()
                fetched.clear()
                oldest.clear()
                // A copy: fail takes the download out of the map.
                downloads.values.toList().forEach { fail(it, "$UNAVAILABLE: Telegram stopped") }
                downloads.clear()
                downloading.clear()
                shown.clear()
            }
            session = fresh
            started.set(false)
            fresh.onUpdate(onUpdate)
            fresh.listen(onAuth)
            lastReason = fresh.stoppedReason()
            help { sweepOutbox() }
            if (fresh.auth.auth == TgAuth.READY && started.compareAndSet(false, true)) loader.execute(::load)
            announce("state", "", "", fresh.auth.auth.name.lowercase())
        }
    }

    private val restarting = Any()
    // restart: end

    /** Stops its threads and listening; the session is the owner's. */
    override fun close() {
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
            begun.remove(id)
            recompute(id)
        }
    }

    /**
     * Marks the chat read up to its newest message, for the owner and for the sender. A request is left alone:
     * a receipt would tell a stranger that it was seen. The chat shows as read at once; a stopped session
     * still clears the mark here and then fails.
     */
    override fun markRead(chatID: String) {
        val id = chatID.toLongOrNull() ?: return
        val (newest, unread) = locked {
            val chat = chats[id] ?: return@locked 0L to false
            if (shown[id]?.request == true) return@locked 0L to false
            val unread = tgUnread(chat) || chat.mentions > 0
            chats[id] = chat.copy(unreadCount = 0, markedUnread = false, mentions = 0, arrived = 0)
            recompute(id)
            chat.lastID to unread
        }
        if (!unread || newest == 0L) return
        session.td.call(
            obj(
                "viewMessages",
                "chat_id" to id,
                "message_ids" to listOf(newest),
                "source" to obj("messageSourceChatHistory"),
                "force_read" to true,
            ),
        )
    }

    /** True while a screen of the app is shown: the owner is online, and the chat on screen is open in TDLib. */
    override fun foreground(on: Boolean) {
        val toClose = locked {
            foreground = on
            if (on) emptyList() else opened.toList().also { opened.clear() }
        }
        try {
            session.td.send(obj("setOption", "name" to "online", "value" to obj("optionValueBoolean", "value" to on)))
            for (chat in toClose) session.td.send(obj("closeChat", "chat_id" to chat))
        } catch (e: Exception) {
            // Closed or stopped: there is nobody to tell.
        }
    }

    /** A page of messages from the phone's own copy, oldest first, strictly before [beforeID] (0 for the newest). */
    override fun messages(chatID: String, beforeMS: Long, beforeID: String): List<Message> {
        val chat = chatNumber(chatID)
        val from = if (beforeID.isEmpty()) 0L else cursor(chat, beforeID)
        if (beforeID.isEmpty() && beforeMS == 0L) enter(chat)
        // The message the page starts from comes back too, and is dropped.
        val asked = if (from == 0L) PAGE_SIZE else PAGE_SIZE + 1
        val found = history(chat, from, asked, onlyLocal = true)
        val page = found
            .filter { from == 0L || it.optLong("id") < from }
            .filter { beforeID.isNotEmpty() || beforeMS == 0L || it.optLong("date") * 1000 < beforeMS }
            .sortedByDescending { it.optLong("id") }
            .take(PAGE_SIZE)
            .reversed()
        locked {
            page.firstOrNull()?.optLong("id")?.let { first -> oldest[chat] = minOf(first, oldest[chat] ?: first) }
        }
        val reactions = locked { chats[chat]?.reactions }
        return page.map { tgMessage(it, nameOf(it), quoteOf(it), reactions, ::userName) }
    }

    /**
     * Asks Telegram for messages older than the oldest one this phone has. TDLib often answers a first ask
     * with less than was wanted, so it asks again, up to three times. True means there was nothing older.
     */
    override fun loadOlder(chatID: String): Boolean {
        val chat = chatNumber(chatID)
        var from = locked { oldest[chat] ?: 0L }
        var got = 0
        repeat(OLDER_TRIES) {
            val older = history(chat, from, PAGE_SIZE + 1, onlyLocal = false)
                .filter { from == 0L || it.optLong("id") < from }
            if (older.isEmpty()) return got == 0
            got += older.size
            from = older.minOf { it.optLong("id") }
            locked { oldest[chat] = minOf(from, oldest[chat] ?: from) }
            if (got >= PAGE_SIZE) return false
        }
        return false
    }

    override fun send(chatID: String, text: String): String {
        val chat = chatNumber(chatID)
        mayWriteTo(chat)
        val sent = session.td.call(
            obj(
                "sendMessage",
                "chat_id" to chat,
                "input_message_content" to obj(
                    "inputMessageText",
                    "text" to obj("formattedText", "text" to text, "entities" to emptyList<Any>()),
                    "clear_draft" to false,
                ),
            ),
        )
        return outcomeOf(chat, sent)
    }

    // Message actions.

    /** Who a user is, as far as this phone knows. The owner has no name here, as in the engine's reactions. */
    private fun userName(id: Long): String = if (id == session.myID) "" else locked { users[id]?.name }.orEmpty()

    /** What a reply points at, read from the phone's own copy of the original, never a stored copy. */
    private fun quoteOf(message: JSONObject): Quote? {
        val target = tgReplyTarget(message)
        if (target == 0L) return null
        val chat = message.optLong("chat_id")
        val id = tgMessageID(chat, target)
        if (locked { id in gone }) return Quote(id, unsent = true)
        val original = try {
            session.td.call(obj("getMessageLocally", "chat_id" to chat, "message_id" to target))
        } catch (e: TdError) {
            return Quote(id, missing = true)
        }
        val body = tgBody(original.optJSONObject("content"))
        return Quote(id, nameOf(original), if (body.length > QUOTE_LENGTH) body.take(QUOTE_LENGTH) + "\u2026" else body)
    }

    /** What the owner's own reaction to a message is now, as emoji. */
    private fun chosen(chat: Long, number: Long): List<String> {
        val message = try {
            session.td.call(obj("getMessageLocally", "chat_id" to chat, "message_id" to number))
        } catch (e: TdError) {
            return emptyList()
        }
        return tgReactions(message).filter { it.mine }.map { it.emoji }
    }

    private fun reactionType(emoji: String) = obj("reactionTypeEmoji", "emoji" to emoji)

    private fun mayAct(chat: Long) {
        if (session.stoppedReason().isNotEmpty()) throw IllegalStateException("Telegram stopped: ${session.stoppedReason()}")
        val (known, request) = locked { (chats[chat] != null) to (shown[chat]?.request == true) }
        if (!known) throw IllegalStateException("Not a Telegram chat")
        if (request) throw IllegalStateException("Accept the request before replying")
    }

    private fun target(messageID: String) = parseTgMessageID(messageID) ?: throw IllegalArgumentException("Not a Telegram message")

    /** Reacts, and so replaces an earlier reaction of the owner's, as on the other networks. */
    override fun react(messageID: String, emoji: String) {
        val (chat, number) = target(messageID)
        mayAct(chat)
        for (earlier in chosen(chat, number).filter { it != emoji }) {
            session.td.call(obj("removeMessageReaction", "chat_id" to chat, "message_id" to number, "reaction_type" to reactionType(earlier)))
        }
        session.td.call(
            obj(
                "addMessageReaction",
                "chat_id" to chat,
                "message_id" to number,
                "reaction_type" to reactionType(emoji),
                "is_big" to false,
                "update_recent_reactions" to true,
            ),
        )
        announce("reaction", chat.toString(), messageID)
    }

    override fun unreact(messageID: String, emoji: String) {
        val (chat, number) = target(messageID)
        mayAct(chat)
        session.td.call(obj("removeMessageReaction", "chat_id" to chat, "message_id" to number, "reaction_type" to reactionType(emoji)))
        announce("reaction", chat.toString(), messageID)
    }

    override fun reply(messageID: String, text: String): String {
        val (chat, number) = target(messageID)
        mayWriteTo(chat)
        val sent = session.td.call(
            obj(
                "sendMessage",
                "chat_id" to chat,
                "reply_to" to obj("inputMessageReplyToMessage", "chat_id" to chat, "message_id" to number),
                "input_message_content" to obj(
                    "inputMessageText",
                    "text" to obj("formattedText", "text" to text, "entities" to emptyList<Any>()),
                    "clear_draft" to false,
                ),
            ),
        )
        return outcomeOf(chat, sent)
    }

    override fun edit(messageID: String, text: String) {
        val (chat, number) = target(messageID)
        mayWriteTo(chat)
        session.td.call(
            obj(
                "editMessageText",
                "chat_id" to chat,
                "message_id" to number,
                "input_message_content" to obj(
                    "inputMessageText",
                    "text" to obj("formattedText", "text" to text, "entities" to emptyList<Any>()),
                    "clear_draft" to false,
                ),
            ),
        )
        announce("message", chat.toString(), messageID)
    }

    /** Takes the message back for everyone: Telegram then removes it, with no line. */
    override fun unsend(messageID: String) {
        val (chat, number) = target(messageID)
        mayAct(chat)
        session.td.call(obj("deleteMessages", "chat_id" to chat, "message_ids" to listOf(number), "revoke" to true))
        locked { gone.add(messageID) }
        announce("message", chat.toString(), messageID)
    }

    /**
     * TDLib reports who reacted to a message now. What is new since the last report is a reaction, and it is news
     * if the message is the owner's. With no earlier report a lone reaction is new and anything more is taken as
     * already known, so that a restart does not bring old reactions back as news.
     */
    private fun reactionsChanged(update: JSONObject) {
        val chat = update.optLong("chat_id")
        val number = update.optLong("message_id")
        val id = tgMessageID(chat, number)
        val shownReactions = update.optJSONObject("interaction_info")?.optJSONArray("reactions")
        val now = LinkedHashMap<String, Pair<String, Long>>()
        var total = 0
        for (i in 0 until (shownReactions?.length() ?: 0)) {
            val reaction = shownReactions?.optJSONObject(i) ?: continue
            total += reaction.optInt("total_count")
            val type = reaction.optJSONObject("type")
            val emoji = if (type?.optString("@type") == "reactionTypeEmoji") type.optString("emoji") else TG_PLACEHOLDER_REACTION
            val senders = reaction.optJSONArray("recent_sender_ids")
            for (j in 0 until (senders?.length() ?: 0)) {
                val sender = senders?.optJSONObject(j) ?: continue
                val user = sender.optLong("user_id")
                if (sender.optString("@type") == "messageSenderUser" && user != session.myID) now["$emoji|$user"] = emoji to user
            }
        }
        val before = reactionsSeen.put(id, now.keys.toSet())
        val fresh = when {
            before != null -> now.filterKeys { it !in before }
            total == 1 -> now
            else -> emptyMap()
        }
        afterwards += { announce("reaction", chat.toString(), id) }
        if (fresh.isEmpty()) return
        afterwards += {
            help {
                val own = try {
                    session.td.call(obj("getMessageLocally", "chat_id" to chat, "message_id" to number)).optBoolean("is_outgoing")
                } catch (e: TdError) {
                    false
                }
                val listed = locked { shown[chat]?.let { !it.request } == true }
                if (own && listed) {
                    for ((emoji, user) in fresh.values) {
                        val name = locked { users[user]?.name }.orEmpty().ifEmpty {
                            try { tgUser(session.td.call(obj("getUser", "user_id" to user))).name } catch (e: Exception) { "" }
                        }
                        announce("reaction", chat.toString(), id, notify = true, emoji = emoji, name = name)
                    }
                }
            }
        }
    }

    /** Sends a failed message again, once; what is not a failed message is refused. */
    override fun retry(messageID: String): String {
        val (chat, number) = parseTgMessageID(messageID) ?: throw IllegalArgumentException("Not a Telegram message")
        mayWriteTo(chat)
        if (!locked { retrying.add(messageID) }) throw IllegalStateException(NOT_FAILED)
        try {
            val message = try {
                session.td.call(obj("getMessage", "chat_id" to chat, "message_id" to number))
            } catch (e: TdError) {
                throw IllegalStateException(NOT_FAILED)
            }
            val state = message.optJSONObject("sending_state")
            if (state?.optString("@type") != "messageSendingStateFailed") throw IllegalStateException(NOT_FAILED)
            if (!state.optBoolean("can_retry", true)) throw IllegalStateException("Telegram will not send this one again")
            val answer = session.td.call(obj("resendMessages", "chat_id" to chat, "message_ids" to listOf(number)))
            val again = answer.optJSONArray("messages")?.optJSONObject(0)
                ?: throw IllegalStateException("Telegram did not send it again")
            locked { outbox.remove(messageID) }?.let { keep(chat, again.optLong("id"), it) }
            return outcomeOf(chat, again)
        } finally {
            locked { retrying.remove(messageID) }
        }
    }

    /**
     * Sends the file once. It is copied first (the screen deletes its own copy when this returns), under its own
     * name, because TDLib sends the name of the file it is given. An empty or unreadable file, or one past
     * [maxFileBytes], sends nothing. The copy stays until the message has gone; a failed one keeps it for [retry].
     */
    override fun sendFile(
        chatID: String,
        path: String,
        kind: MediaKind,
        mime: String,
        name: String,
        width: Int,
        height: Int,
        durationMS: Long,
    ): String {
        val chat = chatNumber(chatID)
        val original = File(path)
        val length = try {
            if (!original.isFile || !original.canRead()) throw java.io.IOException()
            original.length()
        } catch (e: java.io.IOException) {
            throw IllegalArgumentException("The file cannot be read")
        } catch (e: SecurityException) {
            throw IllegalArgumentException("The file cannot be read")
        }
        if (length == 0L) throw IllegalArgumentException("The file is empty")
        if (length > maxFileBytes) throw IllegalArgumentException("The file is too large for Telegram")
        mayWriteTo(chat)
        val folder = File(File(session.dir, OUTBOX), java.util.UUID.randomUUID().toString())
        val copy = File(folder, safeName(name.ifEmpty { original.name }))
        try {
            folder.mkdirs()
            original.inputStream().use { input -> copy.outputStream().use { output -> input.copyTo(output) } }
            if (copy.length() == 0L) throw java.io.IOException()
        } catch (e: java.io.IOException) {
            folder.deleteRecursively()
            throw IllegalArgumentException("The file cannot be read")
        }
        val seconds = ((durationMS + 500) / 1000).toInt()
        val file = obj("inputFileLocal", "path" to copy.path)
        val content = when (kind) {
            MediaKind.PHOTO -> obj("inputMessagePhoto", "photo" to file, "width" to width, "height" to height)
            MediaKind.VIDEO -> obj(
                "inputMessageVideo", "video" to file, "duration" to seconds, "width" to width, "height" to height,
                "supports_streaming" to true,
            )
            MediaKind.VOICE -> obj("inputMessageVoiceNote", "voice_note" to file, "duration" to seconds)
            MediaKind.AUDIO -> obj("inputMessageAudio", "audio" to file, "duration" to seconds)
            MediaKind.FILE -> obj("inputMessageDocument", "document" to file, "disable_content_type_detection" to true)
        }
        val sent = try {
            session.td.call(obj("sendMessage", "chat_id" to chat, "input_message_content" to content))
        } catch (e: Exception) {
            folder.deleteRecursively()
            throw e
        }
        keep(chat, sent.optLong("id"), folder)
        return outcomeOf(chat, sent)
    }

    private fun safeName(name: String): String {
        val cleaned = name.substringAfterLast('/').substringAfterLast('\\').filter { !it.isISOControl() }.trim().take(100)
        return cleaned.ifEmpty { "file" }
    }

    /** Remembers which copy belongs to a message that is on its way, and drops it if that message has already gone. */
    private fun keep(chat: Long, temporary: Long, folder: File) {
        val key = tgMessageID(chat, temporary)
        val finished = locked {
            val ended = outcomes[key]
            when {
                ended == null -> outbox[key] = folder
                !ended.ok -> outbox[tgMessageID(chat, ended.number)] = folder
            }
            ended
        }
        if (finished?.ok == true) folder.deleteRecursively()
    }

    /** Copies older than a week belong to sends that nobody will retry. */
    private fun sweepOutbox() {
        val cutoff = System.currentTimeMillis() - OUTBOX_DAYS * 24 * 3600 * 1000
        File(session.dir, OUTBOX).listFiles()?.forEach { if (it.lastModified() < cutoff) it.deleteRecursively() }
    }

    /** TDLib keeps its own record of when each file was used. */
    override fun touch(messageIDs: List<String>) {}
    /**
     * People by name among the owner's contacts, or one user by public @username. A blank query asks nothing.
     * A channel, a group or a bot found by username is not a person and is not returned.
     */
    override fun search(query: String): List<Person> {
        val text = query.trim()
        if (text.isEmpty()) return emptyList()
        val ids = if (text.startsWith("@")) {
            val username = text.removePrefix("@").trim()
            if (username.isEmpty()) return emptyList()
            val found = try {
                session.td.call(obj("searchPublicChat", "username" to username))
            } catch (e: TdError) {
                // A name nobody has.
                if (e.code == 400 || e.code == 404) return emptyList()
                throw e
            }
            if (found.optJSONObject("type")?.optString("@type") != "chatTypePrivate") return emptyList()
            listOf(found.optJSONObject("type")!!.optLong("user_id"))
        } else {
            val found = session.td.call(obj("searchContacts", "query" to text, "limit" to SEARCH_LIMIT))
            val array = found.optJSONArray("user_ids")
            (0 until (array?.length() ?: 0)).map { array!!.optLong(it) }
        }
        return ids.mapNotNull { id -> userOf(id)?.takeIf { !it.bot && it.id != session.myID }?.let { Person(it.id.toString(), it.name) } }
    }

    // Search and scheduled messages. Telegram keeps its scheduled messages and sends them with the phone off.

    /**
     * Chats by name, and messages by text, caption or file name, from the phone and from Telegram's servers.
     * Channels and archived chats are included, message requests are not.
     */
    override fun searchMessages(query: String): List<SearchHit> {
        val text = query.trim()
        if (text.isEmpty()) return emptyList()
        val hits = LinkedHashMap<String, SearchHit>()
        val found = session.td.call(obj("searchChats", "query" to text, "limit" to SEARCH_LIMIT)).optJSONArray("chat_ids")
        for (i in 0 until (found?.length() ?: 0)) {
            val chat = locked { chats[found!!.optLong(i)] } ?: continue
            if (locked { shown[chat.id]?.request == true }) continue
            val key = ChatKey(network, chat.id.toString())
            hits["chat:${chat.id}"] = SearchHit(key, chat.title, chat.kind != TgKind.PRIVATE, "", chat.preview, chat.lastMS, chat.lastOutgoing)
        }
        for (list in listOf("chatListMain", "chatListArchive")) {
            val answer = session.td.call(
                obj(
                    "searchMessages", "chat_list" to obj(list), "query" to text, "offset" to "",
                    "limit" to SEARCH_LIMIT, "min_date" to 0, "max_date" to 0,
                ),
            )
            val messages = answer.optJSONArray("messages") ?: continue
            for (i in 0 until messages.length()) {
                val raw = messages.optJSONObject(i) ?: continue
                val chat = locked { chats[raw.optLong("chat_id")] } ?: continue
                if (locked { shown[chat.id]?.request == true }) continue
                val message = tgMessage(raw, "")
                val shownText = message.body.ifEmpty { message.media?.name.orEmpty() }
                hits["message:${message.id}"] = SearchHit(
                    ChatKey(network, chat.id.toString()), chat.title, chat.kind != TgKind.PRIVATE,
                    message.id, shownText, message.timestampMS, message.fromMe,
                )
            }
        }
        return hits.values.sortedByDescending { it.timestampMS }
    }

    override val schedules get() = true

    /** Writes the message now and has Telegram send it at [atMS]. A time Telegram would refuse is refused here. */
    override fun schedule(chatID: String, text: String, atMS: Long): ScheduledMessage {
        val chat = chatNumber(chatID)
        mayWriteTo(chat)
        if (text.isBlank()) throw IllegalArgumentException("There is nothing to send")
        mayScheduleAt(atMS)
        val sent = session.td.call(
            obj(
                "sendMessage",
                "chat_id" to chat,
                "options" to sendAt(atMS),
                "input_message_content" to textContent(text),
            ),
        )
        locked { withScheduled.add(chat) }
        return ScheduledMessage(ChatKey(network, chatID), tgMessageID(chat, sent.optLong("id")), text, atMS, ScheduleState.SCHEDULED)
    }

    private fun mayScheduleAt(atMS: Long) {
        if (atMS - System.currentTimeMillis() < MIN_SCHEDULE_MS) throw IllegalArgumentException("Telegram needs a time a little further on")
    }

    private fun sendAt(atMS: Long) = obj(
        "messageSendOptions",
        "scheduling_state" to obj("messageSchedulingStateSendAtDate", "send_date" to (atMS / 1000).toInt()),
    )

    private fun textContent(text: String) = obj(
        "inputMessageText",
        "text" to obj("formattedText", "text" to text, "entities" to emptyList<Any>()),
        "clear_draft" to false,
    )

    /** Every chat Telegram says has scheduled messages, soonest first. */
    override fun scheduled(): List<ScheduledMessage> {
        val found = mutableListOf<ScheduledMessage>()
        for (chat in locked { withScheduled.toList() }) {
            val messages = try {
                session.td.call(obj("getChatScheduledMessages", "chat_id" to chat)).optJSONArray("messages")
            } catch (e: TdError) {
                continue
            }
            if (messages == null || messages.length() == 0) {
                locked { withScheduled.remove(chat) }
                continue
            }
            for (i in 0 until messages.length()) {
                val raw = messages.optJSONObject(i) ?: continue
                val at = raw.optJSONObject("scheduling_state")?.optLong("send_date")?.times(1000) ?: 0L
                found += ScheduledMessage(
                    ChatKey(network, chat.toString()), tgMessageID(chat, raw.optLong("id")), tgBody(raw.optJSONObject("content")),
                    at, ScheduleState.SCHEDULED,
                )
            }
        }
        return found.sortedBy { it.sendAtMS }
    }

    private fun scheduledMessage(id: String): Pair<Long, Long> =
        parseTgMessageID(id) ?: throw IllegalArgumentException("Not a Telegram message")

    override fun editScheduled(id: String, text: String) {
        val (chat, number) = scheduledMessage(id)
        if (text.isBlank()) throw IllegalArgumentException("There is nothing to send")
        session.td.call(obj("editMessageText", "chat_id" to chat, "message_id" to number, "input_message_content" to textContent(text)))
    }

    override fun moveScheduled(id: String, atMS: Long) {
        val (chat, number) = scheduledMessage(id)
        mayScheduleAt(atMS)
        session.td.call(
            obj(
                "editMessageSchedulingState", "chat_id" to chat, "message_id" to number,
                "scheduling_state" to sendAt(atMS).getJSONObject("scheduling_state"),
            ),
        )
    }

    override fun cancelScheduled(id: String) {
        val (chat, number) = scheduledMessage(id)
        session.td.call(obj("deleteMessages", "chat_id" to chat, "message_ids" to listOf(number), "revoke" to true))
    }

    /** Without a scheduling state Telegram sends the message at once. Asked once: a second ask finds nothing to send. */
    override fun sendScheduledNow(id: String): String {
        val (chat, number) = scheduledMessage(id)
        mayWriteTo(chat)
        session.td.call(obj("editMessageSchedulingState", "chat_id" to chat, "message_id" to number))
        return id
    }

    /** The user, from what is known or from TDLib. */
    private fun userOf(id: Long): TgUser? {
        locked { users[id] }?.let { return it }
        return try {
            val found = session.td.call(obj("getUser", "user_id" to id))
            locked { handle(obj("updateUser", "user" to found)) }
            tgUser(found)
        } catch (e: TdError) {
            null
        }
    }

    /** The chat with the person, made if there is none. It is the owner's own choice, so it is no request. */
    override fun startChat(personID: String): String {
        val user = personID.toLongOrNull() ?: throw IllegalArgumentException("Not a Telegram person")
        mayAsk()
        userOf(user) ?: throw IllegalStateException("Telegram does not know that person")
        val chat = session.td.call(obj("createPrivateChat", "user_id" to user, "force" to false))
        val id = chat.optLong("id")
        if (id == 0L) throw IllegalStateException("Telegram did not make the chat")
        locked {
            if (chats[id] == null) handle(obj("updateNewChat", "chat" to chat))
            begun.add(id)
            if (id !in accepted) {
                val next = accepted + id
                writeAccepted(next)
                accepted = next
            }
            recompute(id)
        }
        return id.toString()
    }

    /**
     * A basic group of the people. Members Telegram would not add (privacy settings) do not stop it. When Telegram
     * did not answer, the group may exist: that is said so, and nothing asks again.
     */
    override fun createGroup(name: String, personIDs: List<String>): String {
        val title = name.trim()
        val users = personIDs.map { it.toLongOrNull() ?: throw IllegalArgumentException("Not a Telegram person") }.distinct()
        if (title.isEmpty() || users.size < 2) throw IllegalArgumentException("A group needs a name and two people")
        mayAsk()
        val made = try {
            session.td.call(obj("createNewBasicGroupChat", "user_ids" to users, "title" to title, "message_auto_delete_time" to 0))
        } catch (e: TdError) {
            throw IllegalStateException(e.message?.let { "Telegram refused: ${it.lowercase().replace('_', ' ')}" } ?: "Telegram refused")
        } catch (e: IllegalStateException) {
            throw IllegalStateException("$GROUP_MAYBE_CREATED Telegram did not answer, so the group may exist already")
        }
        val id = made.optLong("chat_id")
        if (id == 0L) throw IllegalStateException("$GROUP_MAYBE_CREATED Telegram did not say which group it made")
        try {
            val chat = session.td.call(obj("getChat", "chat_id" to id))
            locked {
                if (chats[id] == null) handle(obj("updateNewChat", "chat" to chat))
                begun.add(id)
                recompute(id)
            }
        } catch (e: Exception) {
            // The group exists; the list finds it with TDLib's own updates.
            locked { begun.add(id) }
        }
        return id.toString()
    }

    private fun mayAsk() {
        if (session.stoppedReason().isNotEmpty() || session.auth.auth != TgAuth.READY) {
            throw IllegalStateException("Telegram is not connected")
        }
    }
    /** Telegram is never reconnected from here: its state says "not reconnectable", so nothing asks. */
    override fun reconnect(): Unit = throw UnsupportedOperationException("Telegram is not reconnected from here")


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
                if (json.optBoolean("has_scheduled_messages")) withScheduled.add(chat.id)
                recompute(chat.id)
            }
            "updateChatHasScheduledMessages" -> {
                val id = update.optLong("chat_id")
                if (update.optBoolean("has_scheduled_messages")) withScheduled.add(id) else withScheduled.remove(id)
            }
            "updateChatLastMessage" -> change(update) {
                it.withLastMessage(update.optJSONObject("last_message")).copy(
                    mainOrder = mainOrder(update.optJSONArray("positions")),
                    archiveOrder = archiveOrder(update.optJSONArray("positions")),
                )
            }
            "updateChatPosition" -> change(update) {
                val position = update.optJSONObject("position")
                when (position?.optJSONObject("list")?.optString("@type")) {
                    "chatListMain" -> it.copy(mainOrder = position.optLong("order"))
                    "chatListArchive" -> it.copy(archiveOrder = position.optLong("order"))
                    else -> it
                }
            }
            "updateChatRemovedFromList" -> change(update) {
                when (update.optJSONObject("chat_list")?.optString("@type")) {
                    "chatListMain" -> it.copy(mainOrder = 0)
                    "chatListArchive" -> it.copy(archiveOrder = 0)
                    else -> it
                }
            }
            "updateChatReadInbox" -> {
                val id = update.optLong("chat_id")
                val before = chats[id]?.let(::tgUnread) == true
                change(update) {
                    it.copy(unreadCount = update.optInt("unread_count"), arrived = 0, lastRead = update.optLong("last_read_inbox_message_id"))
                }
                // Read here or on another device: a screen may be showing it as unread, and a notification for it.
                if (before && chats[id]?.let(::tgUnread) != true) afterwards += { announce("read", id.toString(), "") }
            }
            "updateFile" -> update.optJSONObject("file")?.let(::fileChanged)
            "updateMessageSendSucceeded" -> sendEnded(update, ok = true)
            "updateMessageSendFailed" -> sendEnded(update, ok = false)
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
            "updateNewMessage" -> update.optJSONObject("message")?.let(::newMessage)
            "updateChatAvailableReactions" -> change(update) { it.copy(reactions = tgAvailableReactions(update.optJSONObject("available_reactions"))) }
            "updateMessageInteractionInfo" -> reactionsChanged(update)
            // An edit, or a message gone for good: the thread shows it as it is now. Never with text, never a notification.
            "updateMessageContent", "updateMessageEdited" -> {
                val chat = update.optLong("chat_id")
                val id = tgMessageID(chat, update.optLong("message_id"))
                afterwards += { announce("message", chat.toString(), id) }
            }
            "updateDeleteMessages" -> if (update.optBoolean("is_permanent") && !update.optBoolean("from_cache")) {
                val chat = update.optLong("chat_id")
                val gone = update.optJSONArray("message_ids")
                for (i in 0 until minOf(gone?.length() ?: 0, MAX_GONE)) {
                    val id = tgMessageID(chat, gone?.optLong(i) ?: 0)
                    this.gone.add(id)
                    afterwards += { announce("message", chat.toString(), id) }
                }
            }
        }
    }

    /**
     * A message that arrived. What it says is for the thread to read; this keeps the chat's unread mark true from
     * the first update (TDLib's count follows in a second one) and tells the screens and the notifier. It is news
     * only when it is incoming, newer than what the owner has read, and in a chat the list shows and is no request:
     * the notifier then still leaves out muted chats and the thread on screen. TDLib sends this for new messages,
     * never for a page of history that was asked for.
     */
    private fun newMessage(message: JSONObject) {
        val chatID = message.optLong("chat_id")
        val number = message.optLong("id")
        val id = tgMessageID(chatID, number)
        if (message.optBoolean("is_outgoing")) {
            // Something the owner wrote, from this phone or another one, means the chat is not a stranger's.
            if (wrote.add(chatID)) recompute(chatID)
            afterwards += { announce("message", chatID.toString(), id) }
            return
        }
        val chat = chats[chatID]
        val news = chat != null && number > chat.lastRead
        if (chat != null && news) {
            val mention = message.optBoolean("contains_unread_mention")
            chats[chatID] = chat.copy(arrived = chat.arrived + 1, mentions = if (mention) maxOf(chat.mentions, 1) else chat.mentions)
            recompute(chatID)
        }
        val listed = shown[chatID]?.let { !it.request } == true
        val notify = news && listed
        afterwards += { announce("message", chatID.toString(), id, notify = notify) }
    }

    /** Applies [edit], if it is known. */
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
        // A chat in the archive is kept for the person's thread; the rows and the lists leave it out.
        if (chat.mainOrder == 0L && chat.archiveOrder == 0L && chat.id !in begun) return null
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
            archived = chat.mainOrder == 0L && chat.archiveOrder > 0 && chat.id !in begun,
            phone = user?.phone.orEmpty(),
            lastIncomingMS = chat.lastIncomingMS,
        )
    }

    private fun announce(
        type: String,
        chatID: String,
        messageID: String,
        status: String = "",
        notify: Boolean = false,
        emoji: String = "",
        name: String = "",
    ) {
        val event = JSONObject()
            .put("emoji", emoji)
            .put("name", name)
            .put("type", type)
            .put("network", network)
            .put("chatID", chatID)
            .put("messageID", messageID)
            .put("notify", notify)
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

    // Messages.

    /** How a send ended: the number the message has now, and whether it went. */
    private class TgSent(val number: Long, val ok: Boolean)

    private fun chatNumber(chatID: String) = chatID.toLongOrNull() ?: throw IllegalArgumentException("Not a Telegram chat")

    /** The message number of [id], which has to be one of [chat]'s. */
    private fun cursor(chat: Long, id: String): Long {
        val (of, number) = parseTgMessageID(id) ?: throw IllegalArgumentException("Not a Telegram message")
        if (of != chat) throw IllegalArgumentException("Not a message of this chat")
        return number
    }

    /** A thread that is shown: the chat is opened in TDLib, and the newest messages are asked of the network once. */
    private fun enter(chat: Long) {
        val (open, firstTime, toClose) = locked {
            if (!foreground) return@locked Triple(false, false, emptyList<Long>())
            val others = opened.filter { it != chat }
            opened.removeAll(others.toSet())
            // Opening a request is not reading it, but it is left unopened all the same.
            val open = shown[chat]?.request != true && opened.add(chat)
            Triple(open, fetched.add(chat), others)
        }
        for (other in toClose) session.td.send(obj("closeChat", "chat_id" to other))
        if (open) session.td.send(obj("openChat", "chat_id" to chat))
        if (firstTime) {
            help {
                if (history(chat, 0, FIRST_FETCH, onlyLocal = false).isNotEmpty()) announce("message", chat.toString(), "")
            }
        }
    }

    private fun history(chat: Long, from: Long, limit: Int, onlyLocal: Boolean): List<JSONObject> {
        val answer = session.td.call(
            obj(
                "getChatHistory",
                "chat_id" to chat,
                "from_message_id" to from,
                "offset" to 0,
                "limit" to limit,
                "only_local" to onlyLocal,
            ),
        )
        val found = answer.optJSONArray("messages") ?: return emptyList()
        return (0 until found.length()).mapNotNull { found.optJSONObject(it) }
    }

    /** Who wrote the message. A user this app has not heard of is asked for once. */
    private fun nameOf(message: JSONObject): String {
        val user = tgSenderUser(message)
        if (user != 0L) {
            locked { users[user] }?.let { return it.name }
            return try {
                val found = session.td.call(obj("getUser", "user_id" to user))
                locked { handle(obj("updateUser", "user" to found)) }
                tgUser(found).name
            } catch (e: Exception) {
                ""
            }
        }
        val chat = tgSenderChat(message)
        return if (chat != 0L) locked { chats[chat]?.title }.orEmpty() else ""
    }

    private fun mayWriteTo(chat: Long) {
        if (session.stoppedReason().isNotEmpty()) throw IllegalStateException("Telegram stopped: ${session.stoppedReason()}")
        val (known, request) = locked { (chats[chat] != null) to (shown[chat]?.request == true) }
        if (!known) throw IllegalStateException("Not a Telegram chat")
        if (isForum(chat.toString())) throw IllegalStateException(FORUM)
        if (request) throw IllegalStateException("Accept the request before replying")
    }

    /**
     * What [sent] (TDLib's answer to a send) came to: waits for TDLib to say it went or failed, for up to
     * [sendWaitMS]. After that the message is still pending and its temporary number is returned.
     */
    private fun outcomeOf(chat: Long, sent: JSONObject): String {
        val temporary = sent.optLong("id")
        val key = tgMessageID(chat, temporary)
        val future = locked {
            outcomes[key]?.let { return@locked CompletableFuture.completedFuture(it) }
            CompletableFuture<TgSent>().also { waiters[key] = it }
        }
        val result = try {
            future.get(sendWaitMS, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            null
        } finally {
            locked { waiters.remove(key) }
        }
        return tgMessageID(chat, result?.number ?: temporary)
    }

    private fun sendEnded(update: JSONObject, ok: Boolean) {
        val message = update.optJSONObject("message") ?: return
        val chat = message.optLong("chat_id")
        val number = message.optLong("id")
        val temporary = tgMessageID(chat, update.optLong("old_message_id"))
        val result = TgSent(number, ok)
        outcomes[temporary] = result
        waiters[temporary]?.complete(result)
        val id = tgMessageID(chat, number)
        outbox.remove(temporary)?.let { folder ->
            if (ok) afterwards += { folder.deleteRecursively() } else outbox[id] = folder
        }
        afterwards += { announce("message", chat.toString(), id) }
        afterwards += { announce("send_status", chat.toString(), id, if (ok) "sent" else "failed") }
    }

    // Files.

    /** One file being downloaded, and every message that waits for it. */
    private class Download(val fileID: Int) {
        val done = CompletableFuture<String>()
        val messages = LinkedHashMap<String, Long>()
        @Volatile var cancelled = false
        /** Set once TDLib has answered the download request: an earlier "not active" is not this download's. */
        @Volatile var requested = false
        @Volatile var lastUpdate = System.nanoTime()
    }

    /**
     * The path of the message's file. A file TDLib has already is returned without a request; otherwise one
     * download is asked for, however many fetches wait for it, and progress is reported as it comes. A file
     * Telegram no longer has, or a download that fails, is "Unavailable".
     */
    override fun fetch(messageID: String): String {
        val (chat, number) = parseTgMessageID(messageID) ?: throw IllegalArgumentException("Not a Telegram message")
        mayFetch()
        val file = fileOf(chat, number)
        tgPath(file).takeIf { it.isNotEmpty() }?.let { return it }
        val fileID = file.optInt("id")
        val (download, first) = locked {
            val running = downloads[fileID]
            val download = running ?: Download(fileID).also { downloads[fileID] = it }
            download.messages[messageID] = chat
            downloading[messageID] = fileID
            download to (running == null)
        }
        try {
            if (first) start(download)
            val path = await(download)
            if (first) help { optimize() }
            return path
        } finally {
            locked {
                download.messages.remove(messageID)
                downloading.remove(messageID)
                if (download.messages.isEmpty() && downloads[fileID] === download) downloads.remove(fileID)
            }
        }
    }

    private fun mayFetch() {
        if (session.auth.auth == TgAuth.ENDED || session.isClosed) throw IllegalStateException("$UNAVAILABLE: Telegram stopped")
    }

    /** The file object of the message now, as TDLib has it. */
    private fun fileOf(chat: Long, number: Long): JSONObject {
        val message = try {
            session.td.call(obj("getMessage", "chat_id" to chat, "message_id" to number))
        } catch (e: TdError) {
            throw IllegalStateException("$UNAVAILABLE: the message is gone")
        }
        return tgContentFile(message.optJSONObject("content")) ?: throw IllegalStateException("This message has no file")
    }

    private fun start(download: Download) {
        try {
            val answer = session.td.call(
                obj("downloadFile", "file_id" to download.fileID, "priority" to 1, "offset" to 0, "limit" to 0, "synchronous" to false),
            )
            locked {
                download.requested = true
                fileChanged(answer)
            }
        } catch (e: TdError) {
            locked { fail(download, "$UNAVAILABLE: Telegram refused it") }
        }
    }

    private fun await(download: Download): String {
        while (true) {
            try {
                return download.done.get(1, TimeUnit.SECONDS)
            } catch (e: TimeoutException) {
                if (System.nanoTime() - download.lastUpdate > STALL_NS) {
                    locked { fail(download, "$UNAVAILABLE: the download stalled") }
                }
            } catch (e: java.util.concurrent.ExecutionException) {
                throw IllegalStateException(e.cause?.message ?: UNAVAILABLE)
            }
        }
    }

    /** Stops the download of the message's file; the fetches waiting for it fail. */
    override fun cancel(messageID: String) {
        val (chat, number) = parseTgMessageID(messageID) ?: throw IllegalArgumentException("Not a Telegram message")
        val fileID = locked { downloading[messageID] } ?: fileOf(chat, number).optInt("id")
        locked { downloads[fileID]?.let { it.cancelled = true; fail(it, "Cancelled") } }
        session.td.call(obj("cancelDownloadFile", "file_id" to fileID, "only_if_pending" to false))
    }

    /** TDLib reported a file: say how far it is, and finish the download that waits for it. */
    private fun fileChanged(file: JSONObject) {
        val download = downloads[file.optInt("id")] ?: return
        val local = file.optJSONObject("local")
        download.lastUpdate = System.nanoTime()
        val path = tgPath(file)
        when {
            path.isNotEmpty() -> {
                report(download, tgSize(file), tgSize(file))
                download.done.complete(path)
            }
            local?.optBoolean("is_downloading_active") == false && download.requested -> fail(download, "$UNAVAILABLE: the download failed")
            else -> report(download, local?.optLong("downloaded_size") ?: 0L, tgSize(file))
        }
    }

    private fun report(download: Download, done: Long, total: Long) {
        for ((messageID, chat) in download.messages) {
            afterwards += { announce("progress", chat.toString(), messageID, "$done/$total") }
        }
    }

    private fun fail(download: Download, why: String) {
        download.done.completeExceptionally(IllegalStateException(why))
        if (downloads[download.fileID] === download) downloads.remove(download.fileID)
    }

    /** Keeps Telegram's files within what is left of the 1 GB cache once Messenger's share is taken off. */
    private fun optimize() {
        val used = File(Engine.dataDir(context), "media").walkTopDown().filter { it.isFile }.sumOf { it.length() }
        val size = maxOf(MIN_CACHE, CACHE - used)
        try {
            session.td.call(
                obj(
                    "optimizeStorage",
                    "size" to size, "ttl" to -1, "count" to -1, "immunity_delay" to -1,
                    "file_types" to emptyList<Any>(), "chat_ids" to emptyList<Any>(), "exclude_chat_ids" to emptyList<Any>(),
                    "return_deleted_file_statistics" to false, "chat_limit" to 0,
                ),
            )
        } catch (e: Exception) {
            // What is on the phone stays until the next download.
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
        const val MAX_GONE = 100
        const val MAX_GONE_KEPT = 2000
        const val QUOTE_LENGTH = 200
        const val SEARCH_LIMIT = 20

        /** Telegram refuses a scheduled time that is nearer than this. */
        const val MIN_SCHEDULE_MS = 15_000L
        const val OUTBOX = "outbox"
        const val OUTBOX_DAYS = 7L
        const val UNAVAILABLE = "Unavailable"
        const val STALL_NS = 120_000_000_000L
        const val CACHE = 1L shl 30
        const val MIN_CACHE = 256L shl 20
        const val PAGE_SIZE = 50
        const val FIRST_FETCH = 30
        const val OLDER_TRIES = 3
        const val MAX_OUTCOMES = 200
        const val NOT_FAILED = "Not a failed message"
        const val FORUM = "Topics are not supported yet. Reply in the official Telegram app."
    }
}
