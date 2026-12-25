package dev.polymatheiia.pigeon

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
    /** Told when the owner's log out has finished. */
    private val onLoggedOut: (TelegramSource) -> Unit = {},
    private val link: (chatID: String, isGroup: Boolean) -> Unit = { _, _ -> },
) : Source, Searchable, Schedulable, CallControl {
    /** The current session: [restart] replaces it, because an ended session is never reused. */
    @Volatile var session: TelegramSession = first
        private set

    override val network = first.network
    override val calls: CallControl get() = this
    override val label: String get() = Accounts.label(network) { session.myName }

    /** The account said its name, which may be another one's than before a new login. */
    private fun named() {
        Accounts.forget(network)
        if (label != NetworkKind.TELEGRAM.label) announce("state", "", "", session.auth.auth.name.lowercase())
    }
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
    /** Chats the owner is known to have written in. What only Telegram's servers could tell is also kept in a file. */
    private val wrote = HashSet<Long>()
    private val probed = HashSet<Long>()
    private val linked = HashSet<Long>()
    /** Chats that Telegram says hold scheduled messages. */
    private val withScheduled = HashSet<Long>()
    /** The calls that ring and have not ended, by TDLib's id, with the user who calls. */
    private val ringing = HashMap<Int, Long>()
    private var accepted: Set<Long> = readIds(ACCEPTED)
    private var foundWritten: Set<Long> = readIds(WROTE).also(wrote::addAll)
    private val afterwards = ArrayList<() -> Unit>()
    private val opened = HashSet<Long>()
    private val fetched = HashSet<Long>()
    private val oldest = HashMap<Long, Long>()

    /** The chats Telegram has said it has nothing older of. */
    private val ended = HashSet<Long>()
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

    /** Every session uses the same directory. */
    private val kept = TelegramKept(context, File(first.dir, MEDIA))

    private val files = TelegramFiles(object : TelegramFilesHost {
        override val session get() = this@TelegramSource.session
        override fun <T> locked(block: () -> T) = this@TelegramSource.locked(block)
        override fun later(task: () -> Unit) { afterwards += task }
        override fun progress(chat: Long, messageID: String, detail: String) = announce("progress", chat.toString(), messageID, detail)
        override fun help(task: () -> Unit) = this@TelegramSource.help(task)
        override val kept get() = this@TelegramSource.kept
        override val mediaDir get() = File(Engine.dataDir(context), "media")
        override val accounts get() = Accounts.added(context, NetworkKind.TELEGRAM).size
    })
    /** Who reacted with what to a message, as last reported, to tell a new reaction from one already known. Bounded. */
    private val reactionsSeen = object : LinkedHashMap<String, Set<String>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Set<String>>?) = size > MAX_GONE_KEPT
    }
    private val waiters = HashMap<String, CompletableFuture<TgSent>>()
    private val outcomes = object : LinkedHashMap<String, TgSent>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, TgSent>?) = size > MAX_OUTCOMES
    }
    private var foreground = false

    /** What [chats] returns. */
    private val shown = ConcurrentHashMap<Long, Chat>()

    // Threads of its own: one loads the chat list, one answers everything else.
    private val loader = Executors.newSingleThreadExecutor { task -> Thread(task, "telegram-source-load").apply { isDaemon = true } }
    private val helper = Executors.newSingleThreadExecutor { task -> Thread(task, "telegram-source-help").apply { isDaemon = true } }
    /** Asks Telegram about strangers, one at a time: after a login there are many, and nothing else waits for them. */
    private val strangers = Executors.newSingleThreadExecutor { task -> Thread(task, "telegram-source-strangers").apply { isDaemon = true } }
    private val started = AtomicBoolean()
    private val closed = AtomicBoolean()

    @Volatile private var lastReason = first.stoppedReason()

    private val onAuth: (TgAuthState) -> Unit = { state ->
        if (state.auth == TgAuth.READY && started.compareAndSet(false, true)) loader.execute(::load)
        // TDLib deletes its files with the login, and so do we. The app closing is no such end.
        if (state.auth == TgAuth.ENDED && !session.isClosed) help(::wipe)
        val reason = session.stoppedReason()
        if (reason != lastReason) {
            lastReason = reason
            announce("state", "", "", state.auth.name.lowercase())
        }
        if (state.gone) onLoggedOut(this)
    }
    private val onUpdate: (JSONObject) -> Unit = { update -> locked { handle(update) } }

    init {
        session.onUpdate(onUpdate)
        session.listen(onAuth)
        session.onNamed = ::named
        help { sweepOutbox() }
        if (session.auth.gone) onLoggedOut(this)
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
            if (old.auth.auth == TgAuth.ENDED) wipe()
            val fresh = make()
            locked {
                chats.clear()
                users.clear()
                channels.clear()
                forums.clear()
                scopes.clear()
                // Another account may log in next.
                wrote.clear()
                foundWritten = emptySet()
                File(old.dir, WROTE).delete()
                probed.clear()
                begun.clear()
                opened.clear()
                fetched.clear()
                oldest.clear()
                ended.clear()
                files.failAll()
                shown.clear()
            }
            session = fresh
            started.set(false)
            fresh.onUpdate(onUpdate)
            fresh.listen(onAuth)
            fresh.onNamed = ::named
            lastReason = fresh.stoppedReason()
            help { sweepOutbox() }
            if (fresh.auth.auth == TgAuth.READY && started.compareAndSet(false, true)) loader.execute(::load)
            announce("state", "", "", fresh.auth.auth.name.lowercase())
        }
    }

    /**
     * The account was logged out of: nothing of it is listed or kept. A log out that ends at a later start leaves no
     * ended session, so this cannot wait for one.
     */
    fun forgetLogin() {
        wipe()
        locked {
            chats.clear()
            shown.clear()
        }
    }

    /** What was fetched, what never went out and whom the owner knew, of a login that is over. */
    private fun wipe() {
        kept.clear()
        File(session.dir, OUTBOX).deleteRecursively()
        // Now and not at the next [restart]: the app may start again before another account logs in.
        locked {
            accepted = emptySet()
            foundWritten = emptySet()
            wrote.clear()
            File(session.dir, ACCEPTED).delete()
            File(session.dir, WROTE).delete()
        }
    }

    private val restarting = Any()
    // restart: end

    /**
     * A barrier for tests: returns when everything the source's two work threads were given before the call has run, and
     * what that work gave them in turn (the loader hands to the helper and back). Not for production.
     */
    internal fun idle() {
        repeat(2) {
            session.idle()
            for (executor in listOf(loader, helper, strangers)) {
                runCatching { executor.submit {}.get(10, TimeUnit.SECONDS) }
            }
        }
    }

    override fun loggedIn() = session.auth.auth == TgAuth.READY

    /** Stops its threads and listening; the session is the owner's. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        session.offUpdate(onUpdate)
        session.unlisten(onAuth)
        loader.shutdownNow()
        helper.shutdownNow()
        strangers.shutdownNow()
        lookups.shutdownNow()
    }

    /** [close], and the session too, for an account that is being removed. Waits for TDLib: not on the main thread. */
    fun shutDown() {
        close()
        // A restart that is under way finishes first, so that its session is the one closed.
        synchronized(restarting) { session.close() }
    }

    /** True when the chat is a forum supergroup: readable here, but replies go to the official app. */
    fun isForum(chatID: String): Boolean = synchronized(lock) {
        val chat = chatID.toLongOrNull()?.let { chats[it] }
        chat != null && chat.kind == TgKind.SUPERGROUP && chat.peer in forums
    }

    override fun chats(): List<Chat> = shown.values.toList()

    override fun state() = SourceState(stopped = session.stoppedReason())
    override fun canStartChat() = session.auth.auth == TgAuth.READY

    override fun acceptRequest(chatID: String) {
        val id = chatID.toLongOrNull() ?: throw IllegalArgumentException("Not a Telegram chat")
        locked {
            if (id !in accepted) {
                val next = accepted + id
                writeIds(ACCEPTED, next)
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
        return page.map { files.shown(tgMessage(it, nameOf(it), quoteOf(it), reactions, ::userName), it) }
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
            if (older.isEmpty()) {
                if (got == 0) locked { ended += chat }
                return got == 0
            }
            got += older.size
            from = older.minOf { it.optLong("id") }
            locked { oldest[chat] = minOf(from, oldest[chat] ?: from) }
            if (got >= PAGE_SIZE) return false
        }
        return false
    }

    override fun nothingOlder(chatID: String): Boolean = chatNumber(chatID).let { chat -> locked { chat in ended } }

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

    private val host = object : TelegramHost {
        override val session get() = this@TelegramSource.session
        override val network get() = this@TelegramSource.network
        override fun <T> locked(block: () -> T) = this@TelegramSource.locked(block)
        override fun mayAct(chat: Long) = this@TelegramSource.mayAct(chat)
        override fun mayWriteTo(chat: Long) = this@TelegramSource.mayWriteTo(chat)
        override fun outcomeOf(chat: Long, sent: JSONObject) = this@TelegramSource.outcomeOf(chat, sent)
        override fun announce(type: String, chatID: String, messageID: String) = this@TelegramSource.announce(type, chatID, messageID)
        override fun nameOf(message: JSONObject) = this@TelegramSource.nameOf(message)
    }
    private val actions = TelegramActions(host, gone)
    private val scheduling = TelegramScheduling(host, withScheduled)

    /** Who a user is, as far as this phone knows. The owner has no name here, as in the engine's reactions. */
    private fun userName(id: Long): String = if (id == session.myID) "" else locked { users[id]?.name }.orEmpty()

    private fun quoteOf(message: JSONObject): Quote? = actions.quoteOf(message)

    private fun mayAct(chat: Long) {
        if (session.stoppedReason().isNotEmpty()) throw IllegalStateException("Telegram stopped: ${session.stoppedReason()}")
        val (known, request) = locked { (chats[chat] != null) to (shown[chat]?.request == true) }
        if (!known) throw IllegalStateException("Not a Telegram chat")
        if (request) throw IllegalStateException("Accept the request before replying")
    }

    override fun react(messageID: String, emoji: String) = actions.react(messageID, emoji)

    override fun unreact(messageID: String, emoji: String) = actions.unreact(messageID, emoji)

    override fun reply(messageID: String, text: String): String = actions.reply(messageID, text)

    override fun edit(messageID: String, text: String) = actions.edit(messageID, text)

    override fun unsend(messageID: String) = actions.unsend(messageID)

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
     * name and decrypted, because TDLib reads the file itself and sends its name. An empty or unreadable file, or one past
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
            Vault.open(context, original).use { it.size }
        } catch (e: java.io.IOException) {
            throw IllegalArgumentException("The file cannot be read")
        } catch (e: SecurityException) {
            throw IllegalArgumentException("The file cannot be read")
        }
        if (length == 0L) throw IllegalArgumentException("The file is empty")
        if (length > maxFileBytes) throw IllegalArgumentException("The file is too large for Telegram")
        mayWriteTo(chat)
        val folder = File(File(session.dir, OUTBOX), java.util.UUID.randomUUID().toString())
        val copy = File(folder, safeName(name.ifEmpty { original.name.removeSuffix(Vault.SUFFIX) }))
        try {
            folder.mkdirs()
            Vault.open(context, original).stream().use { input -> copy.outputStream().use { output -> input.copyTo(output) } }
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

    override fun touch(messageIDs: List<String>) = kept.touch(messageIDs)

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

    override val searches get() = this
    override val schedules get() = this

    // Telegram sends its scheduled messages itself: the phone has nothing to run, tell or wait for.
    override fun runDue() {}
    override fun scheduledNotices(): List<ScheduledMessage> = emptyList()
    override fun scheduledNoticed(id: String) {}
    override fun nextDueMS(): Long = 0

    override fun schedule(chatID: String, text: String, atMS: Long): ScheduledMessage = scheduling.schedule(chatID, text, atMS)

    override fun scheduled(): List<ScheduledMessage> = scheduling.scheduled()

    override fun editScheduled(id: String, text: String) = scheduling.editScheduled(id, text)

    override fun moveScheduled(id: String, atMS: Long) = scheduling.moveScheduled(id, atMS)

    override fun cancelScheduled(id: String) = scheduling.cancelScheduled(id)

    override fun sendScheduledNow(id: String): String = scheduling.sendScheduledNow(id)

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
                writeIds(ACCEPTED, next)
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
            "updateFile" -> update.optJSONObject("file")?.let(files::fileChanged)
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
            "updateCall" -> update.optJSONObject("call")?.let(::callChanged)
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
                val ids = List(gone?.length() ?: 0) { tgMessageID(chat, gone!!.optLong(it)) }
                afterwards += { help { kept.forget(ids) } }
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

    /**
     * A call changed. Only an incoming call that is waiting rings; whatever it becomes next (answered on another device,
     * hung up, missed, an error) ends the ring. Nothing here answers: the media is not this app's.
     */
    private fun callChanged(call: JSONObject) {
        val id = call.optInt("id")
        val user = call.optLong("user_id")
        val video = call.optBoolean("is_video")
        val waiting = !call.optBoolean("is_outgoing") && call.optJSONObject("state")?.optString("@type") == "callStatePending"
        if (waiting && id !in ringing) {
            ringing[id] = user
            afterwards += { announce("call", user.toString(), id.toString(), status = "ringing", video = video) }
        } else if (!waiting && ringing.remove(id) != null) {
            afterwards += { announce("call", user.toString(), id.toString(), status = "ended", video = video) }
        }
    }

    /** Declines a call that rings. TDLib says the call ended with the update that follows. */
    override fun decline(callID: String, video: Boolean) {
        val id = callID.toIntOrNull() ?: throw IllegalArgumentException("Not a Telegram call")
        mayAsk()
        try {
            session.td.call(
                obj(
                    "discardCall", "call_id" to id, "is_disconnected" to false, "invite_link" to "",
                    "duration" to 0, "is_video" to video, "connection_id" to 0,
                ),
            )
        } catch (e: TdError) {
            throw IllegalStateException(e.message?.let { "Telegram refused: ${it.lowercase().replace('_', ' ')}" } ?: "Telegram refused")
        }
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
        video: Boolean = false,
    ) {
        val event = JSONObject()
            .put("video", video)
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
            return askForUser(user, message.optLong("chat_id"))
        }
        val chat = tgSenderChat(message)
        return if (chat != 0L) locked { chats[chat]?.title }.orEmpty() else ""
    }

    /** Users being asked for, so that two messages of one stranger make one request. */
    private val asking = java.util.concurrent.ConcurrentHashMap<Long, java.util.concurrent.Future<String>>()
    private val lookups = Executors.newCachedThreadPool { task -> Thread(task, "telegram-source-user").apply { isDaemon = true } }

    /**
     * A user this app has not heard of is asked for once. A reader waits for the name only briefly: a slow network must
     * not hold up the reads that notifications, banners and every screen share. The ask goes on, and the thread is told
     * when the name is known.
     */
    private fun askForUser(user: Long, chat: Long): String {
        val now = System.currentTimeMillis()
        // A lookup that failed is not repeated for a minute; and while the network is slow no reader waits for a name.
        if (now - (failedLookups[user] ?: 0L) < LOOKUP_PAUSE_MS) return ""
        val future = asking.computeIfAbsent(user) {
            lookups.submit<String> {
                try {
                    val found = session.td.call(obj("getUser", "user_id" to user))
                    locked { handle(obj("updateUser", "user" to found)) }
                    tgUser(found).name.also { announce("chat", chat.toString(), "") }
                } catch (e: Exception) {
                    failedLookups[user] = System.currentTimeMillis()
                    ""
                } finally {
                    asking.remove(user)
                }
            }
        }
        if (now < slowUntil) return ""
        return try {
            future.get(NAME_WAIT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: Exception) {
            if (e is java.util.concurrent.TimeoutException) slowUntil = System.currentTimeMillis() + LOOKUP_PAUSE_MS
            ""
        }
    }

    private val failedLookups = java.util.concurrent.ConcurrentHashMap<Long, Long>()
    @Volatile private var slowUntil = 0L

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

    override fun fetch(messageID: String): String = files.fetch(messageID)

    override fun profilePicture(chatID: String): String = files.picture(chatNumber(chatID))

    override fun cancel(messageID: String) = files.cancel(messageID)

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

    /**
     * Whether the owner ever wrote in the chat: from the newest messages TDLib has on the phone, or else from Telegram.
     * After a login the phone holds little more than each chat's last message, so its own copy cannot say no.
     */
    private fun probe(id: Long) {
        val session = this.session
        val local = try {
            anyOutgoing(history(id, 0, 100, onlyLocal = true))
        } catch (e: Exception) {
            locked { probed.remove(id) }
            return
        }
        if (local) return ownerWrote(session, id, keep = false)
        try {
            strangers.execute {
                try {
                    if (searchOwn(session, id)) ownerWrote(session, id, keep = true)
                } catch (e: Exception) {
                    // Asked again with the chat's next change.
                    locked { probed.remove(id) }
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            // Closed.
        }
    }

    private fun anyOutgoing(messages: List<JSONObject>) = messages.any { it.optBoolean("is_outgoing") }

    /** Asks Telegram for one message of the owner's in the chat. A search opens and reads nothing: the other person is not told. */
    private fun searchOwn(session: TelegramSession, id: Long): Boolean {
        val found = session.td.call(
            obj(
                "searchChatMessages", "chat_id" to id, "query" to "",
                "sender_id" to obj("messageSenderUser", "user_id" to session.myID),
                "from_message_id" to 0, "offset" to 0, "limit" to 1,
            ),
        ).optJSONArray("messages") ?: return false
        return anyOutgoing((0 until found.length()).mapNotNull { found.optJSONObject(it) })
    }

    /** [keep]: what the phone could not tell is written down, so that the next start need not ask Telegram again. */
    private fun ownerWrote(session: TelegramSession, id: Long, keep: Boolean) = locked {
        // An answer of a session that was replaced meanwhile is about another login.
        if (session !== this.session) return@locked
        wrote.add(id)
        if (keep) {
            foundWritten = foundWritten + id
            runCatching { writeIds(WROTE, foundWritten) }
        }
        recompute(id)
    }

    // Lists of chats kept in the session's folder: whom the owner accepted, and whom they are known to have written to.

    private fun readIds(name: String): Set<Long> = try {
        File(session.dir, name).takeIf { it.isFile }?.readLines()?.mapNotNull { it.trim().toLongOrNull() }?.toSet().orEmpty()
    } catch (e: Exception) {
        emptySet()
    }

    /** Written whole beside the file and moved over it, so a crash leaves the old list or the new one. */
    private fun writeIds(name: String, ids: Set<Long>) {
        session.dir.mkdirs()
        val file = File(session.dir, name)
        val temp = File(session.dir, "$name.tmp")
        temp.writeText(ids.joinToString("") { "$it\n" })
        if (!temp.renameTo(file)) {
            file.delete()
            check(temp.renameTo(file)) { "Could not save the $name chats" }
        }
    }

    private companion object {
        const val ACCEPTED = "accepted"
        const val WROTE = "wrote"
        const val PRIVATE_SCOPE = "notificationSettingsScopePrivateChats"
        const val GROUP_SCOPE = "notificationSettingsScopeGroupChats"
        const val PAGE = 100
        const val MAX_PAGES = 100_000
        const val MAX_GONE = 100
        const val MAX_GONE_KEPT = 2000
        const val SEARCH_LIMIT = 20

        /** How long a read waits for an unknown sender's name. */
        const val NAME_WAIT_MS = 1000L
        const val LOOKUP_PAUSE_MS = 60_000L

        const val OUTBOX = "outbox"
        const val MEDIA = "media"
        const val OUTBOX_DAYS = 7L
        const val PAGE_SIZE = 50
        const val FIRST_FETCH = 30
        const val OLDER_TRIES = 3
        const val MAX_OUTCOMES = 200
        const val NOT_FAILED = "Not a failed message"
        const val FORUM = "Topics are not supported yet. Reply in the official Telegram app."
    }
}
