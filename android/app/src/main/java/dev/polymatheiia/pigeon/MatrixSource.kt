package dev.polymatheiia.pigeon

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** A send that failed because this login is not verified: the screen that shows it leads to where that is done. */
class MatrixUnverified(val slot: String, message: String, cause: Throwable) : IllegalStateException(message, cause)

/**
 * One Matrix account as a [Source]. A message's ID is its room's and its event's, because actions get only that. The
 * chat list is kept in memory and read anew on the source's own thread: the SDK's callbacks must not wait for the SDK.
 */
class MatrixSource(
    val session: MatrixSession,
    override val network: String,
    /** Whether others are told what the owner has read. */
    private val publicReceipts: () -> Boolean = { true },
    /** Whether others see that the owner is typing. */
    private val showsTyping: () -> Boolean = { false },
    firstPauseMS: Long = 5_000,
    /** How long a notification keeps its room unread while the SDK has not said so itself. */
    private val newsMS: Long = 60_000,
) : Source {
    private val context = session.context

    override val label: String get() = Accounts.label(network) { session.userID.orEmpty() }

    override val groupNotice: String get() = context.getString(R.string.matrix_group_notice)
    override val requestDeleteNote: String get() = context.getString(R.string.matrix_request_delete_note)
    override val maxFileBytes = 100_000_000L

    /** Where this source's events go (see [parseEvent]); set by whoever owns the source. */
    @Volatile var emit: (String) -> Unit = {}

    private val worker = ScheduledThreadPoolExecutor(1) { task -> Thread(task, "matrix-$network").apply { isDaemon = true } }
        .apply { executeExistingDelayedTasksAfterShutdownPolicy = false }
    @Volatile private var shown: List<Chat>? = null
    private val reading = Any()

    /** The rooms whose first message has been loaded: there is nothing older. */
    private val ended = ConcurrentHashMap.newKeySet<String>()

    /**
     * Rooms that a notification was for, and when. The SDK says so before its room list and unread counts have caught
     * up, and the notifier posts nothing for a chat that is missing or read.
     */
    private val news = ConcurrentHashMap<String, Long>()

    private val kept = TelegramKept(context, File(session.dir, "media"))
    private val notices = File(session.dir, "notices" + Vault.SUFFIX)

    private val heard = object : MatrixListener {
        override fun roomsChanged() = later { refresh() }
        override fun timelineChanged(roomID: String) = later { announce("message", roomID, "") }
        override fun notification(roomID: String, eventID: String) = later { notify(roomID, eventID) }
        override fun signedOut(soft: Boolean) = later { announce("state", "", "") }
        override fun signedIn() = later {
            // Nothing to do when its client runs already.
            connect()
            announce("state", "", "")
        }
        override fun identityChanged(roomID: String, userID: String) = later { keyChanged(roomID, userID) }
    }

    private val connector = MatrixConnector(session, { announce("state", "", "") }, firstPauseMS)

    /** Goes on with the kept login, and keeps at it while the server cannot be reached. */
    fun connect() = connector.now()

    override fun foreground(on: Boolean) {
        if (on && connector.unreached) connector.now()
    }

    init {
        // One source to a process and account: what is there now was left by a run that was killed.
        File(session.dir, "plain").deleteRecursively()
        session.listen(heard)
    }

    private fun later(task: () -> Unit) {
        try {
            worker.execute {
                // Nothing is logged: what failed may hold what a message said.
                runCatching(task)
            }
        } catch (e: RejectedExecutionException) {
            // Closed.
        }
    }

    /** A barrier for tests: returns when what the SDK told before the call has been handled. */
    internal fun idle() {
        worker.submit {}.get(10, TimeUnit.SECONDS)
    }

    private fun announce(type: String, chatID: String, messageID: String, notify: Boolean = false) {
        emit(
            JSONObject().put("type", type).put("network", network).put("chatID", chatID)
                .put("messageID", messageID).put("notify", notify).put("status", "").toString(),
        )
    }

    private fun gateway(): MatrixGateway =
        checkNotNull(session.gateway.takeIf { session.loggedIn }) { context.getString(R.string.matrix_not_signed_in) }

    private fun refresh(): List<Chat> {
        // One at a time, or a slow read puts an old list over a newer one. Nothing is told while the lock is held.
        val (before, now) = synchronized(reading) {
            // A login that the server ended has no client: its chats stay as they were.
            if (session.gateway == null && session.stoppedReason().isNotEmpty()) return shown.orEmpty()
            val listed = session.gateway?.rooms().orEmpty()
            news.values.removeIf { System.currentTimeMillis() - it >= newsMS }
            val unlisted = news.keys.filter { id -> listed.none { it.id == id } }.mapNotNull { session.gateway?.roomNow(it) }
            val rooms = (unlisted + listed).map { room ->
                // Once the SDK counts it itself, its count is what goes.
                if (room.unread) news.remove(room.id)
                if (news.containsKey(room.id)) room.copy(unread = true) else room
            }
            val made = rooms.map { room ->
                Chat(
                    ChatKey(network, room.id), room.name, room.preview, room.lastActivityMS,
                    isGroup = !room.isDirect, unread = room.unread, muted = room.muted, request = room.invite,
                    lastIncomingMS = room.lastIncomingMS, encrypted = room.encrypted,
                    encryptionUnknown = room.encryptionUnknown,
                )
            }
            shown.orEmpty().associateBy { it.key.id }.also { shown = made } to made
        }
        for (chat in now) if (before[chat.key.id] != chat) announce("chat", chat.key.id, "")
        for (gone in before.keys - now.mapTo(HashSet()) { it.key.id }) announce("chat", gone, "")
        return now
    }

    override fun chats(): List<Chat> = shown ?: refresh()

    private fun notify(roomID: String, eventID: String) {
        val item = gateway().peek(roomID, eventID)
        val room = gateway().roomNow(roomID)
        val quiet = item?.own == true || room?.muted == true || room?.invite == true
        if (!quiet) {
            news[roomID] = System.currentTimeMillis()
            // Read elsewhere before the SDK counted it, the room gets no update that would end this.
            worker.schedule({ runCatching { refresh() } }, newsMS + 100, TimeUnit.MILLISECONDS)
        }
        refresh()
        announce("message", roomID, id(roomID, eventID), notify = !quiet)
    }

    private fun id(roomID: String, eventID: String) = "$roomID $eventID"

    /** The room and the event of a message's ID. */
    private fun parts(messageID: String): Pair<String, String> {
        val cut = messageID.lastIndexOf(' ')
        require(cut > 0) { context.getString(R.string.matrix_message_gone) }
        return messageID.substring(0, cut) to messageID.substring(cut + 1)
    }

    private fun item(roomID: String, eventID: String): MatrixItem =
        checkNotNull(gateway().items(roomID).firstOrNull { it.eventID == eventID }) { context.getString(R.string.matrix_message_gone) }

    private fun message(roomID: String, item: MatrixItem): Message {
        val id = id(roomID, item.eventID)
        val body = when (item.kind) {
            MatrixKind.DELETED -> context.getString(R.string.matrix_deleted)
            MatrixKind.UNDECRYPTABLE -> context.getString(R.string.matrix_waiting_for_key)
            MatrixKind.CALL -> context.getString(R.string.matrix_call)
            else -> item.body
        }
        val answerable = item.kind == MatrixKind.TEXT || item.kind == MatrixKind.FILE
        val sent = item.status == "sent"
        return Message(
            id, item.senderName, body, item.status, item.timestampMS, item.own,
            media = item.file?.let { file ->
                val path = kept.find(id, file.source)?.path.orEmpty()
                Media(file.kind, file.name, file.mime, file.size, path, file.width, file.height, file.durationMS)
            },
            reactions = item.reactions.map { Reaction(it.emoji, it.senders.size, it.mine) },
            replyTo = item.replyTo?.let { it.copy(messageID = id(roomID, it.messageID)) },
            edited = item.edited,
            unverified = item.unverified,
            unsent = item.kind == MatrixKind.DELETED,
            actions = Allowed(
                react = answerable && sent,
                reply = answerable && sent,
                edit = item.kind == MatrixKind.TEXT && item.own && sent,
                // One not sent yet is taken out of the queue instead.
                unsend = answerable && item.own,
            ),
        )
    }

    /** The loaded messages of a room and the app's own lines about it, oldest first, in the server's order. */
    private fun thread(roomID: String): List<Message> {
        val messages = gateway().items(roomID).map { message(roomID, it) }.toMutableList()
        for (notice in notices(roomID)) {
            val at = messages.indexOfFirst { it.timestampMS > notice.timestampMS }
            messages.add(if (at < 0) messages.size else at, notice)
        }
        return messages
    }

    override fun messages(chatID: String, beforeMS: Long, beforeID: String): List<Message> {
        var all = thread(chatID)
        // A room that was just opened may hold little more than its last message.
        if (beforeMS == 0L && all.size < PAGE && chatID !in ended) {
            loadOlder(chatID)
            all = thread(chatID)
        }
        if (beforeMS == 0L) return all.takeLast(PAGE)
        val at = all.indexOfFirst { it.id == beforeID }
        return (if (at >= 0) all.subList(0, at) else all.filter { it.timestampMS < beforeMS }).takeLast(PAGE)
    }

    override fun arrived(chatID: String, messageID: String): Message? {
        val (room, event) = parts(messageID)
        return gateway().peek(room, event)?.let { message(room, it) }
    }

    override fun loadOlder(chatID: String): Boolean {
        if (chatID in ended) return true
        val reached = gateway().older(chatID)
        if (reached) ended.add(chatID)
        return reached
    }

    override fun nothingOlder(chatID: String) = chatID in ended

    private fun text(body: String) = JSONObject().put("msgtype", "m.text").put("body", body)

    private fun post(roomID: String, content: JSONObject): String =
        posting(roomID) { id(roomID, gateway().send(roomID, "m.room.message", content.toString())) }

    /**
     * An encrypted room takes nothing from a login that is not verified: the SDK will not hand it the room's key. That
     * failure is said as what the owner can do about it, and any other as it is.
     */
    private fun <T> posting(roomID: String, send: () -> T): T = try {
        send()
    } catch (e: Exception) {
        val unverified = runCatching {
            gateway().rooms().any { it.id == roomID && it.encrypted } && !gateway().trust().verified
        }.getOrDefault(false)
        if (unverified) throw MatrixUnverified(network, context.getString(R.string.matrix_verify_first), e)
        throw e
    }

    override fun send(chatID: String, text: String): String = post(chatID, text(text))

    /** A text goes to the server at once, past any queue: its ID is the server's answer. */
    override fun sentStatus(chatID: String, messageID: String) = "sent"

    override fun reply(messageID: String, text: String): String {
        val (room, event) = parts(messageID)
        val relation = JSONObject().put("m.in_reply_to", JSONObject().put("event_id", event))
        // A reply to a message of a thread stays in that thread.
        item(room, event).threadRoot?.let { relation.put("rel_type", "m.thread").put("event_id", it).put("is_falling_back", false) }
        return post(room, text(text).put("m.relates_to", relation))
    }

    override fun edit(messageID: String, text: String) {
        val (room, event) = parts(messageID)
        val content = text("* $text")
            .put("m.new_content", text(text))
            .put("m.relates_to", JSONObject().put("rel_type", "m.replace").put("event_id", event))
        post(room, content)
    }

    override fun unsend(messageID: String) {
        val (room, event) = parts(messageID)
        // A file that is not sent yet goes by its place in the queue: the server has nothing to redact.
        val waiting = gateway().items(room).firstOrNull { it.eventID == event }?.let { it.status != "sent" } == true
        if (waiting) check(gateway().abandon(room, event)) { context.getString(R.string.matrix_already_sent) }
        else gateway().redact(room, event)
    }

    override fun react(messageID: String, emoji: String) = reaction(messageID, emoji, wanted = true)

    override fun unreact(messageID: String, emoji: String) = reaction(messageID, emoji, wanted = false)

    /** The SDK only flips a reaction, so it is asked only when the flip is what is wanted. */
    private fun reaction(messageID: String, emoji: String, wanted: Boolean) {
        val (room, event) = parts(messageID)
        val there = item(room, event).reactions.any { it.mine && it.emoji == emoji }
        if (there != wanted) gateway().toggleReaction(room, event, emoji)
    }

    override fun sendFile(chatID: String, path: String, kind: MediaKind, mime: String, name: String, width: Int, height: Int, durationMS: Long): String {
        // The SDK names a file after its path, and reads it plain.
        val copy = File(plain(), File(name).name.ifEmpty { "file" })
        try {
            val from = File(path)
            if (from.name.endsWith(Vault.SUFFIX)) Vault.open(context, from).stream().use { input -> copy.outputStream().use(input::copyTo) }
            else from.copyTo(copy)
            val upload = MatrixUpload(copy.path, kind, mime, width, height, durationMS)
            return posting(chatID) { id(chatID, gateway().sendFile(chatID, upload)) }
        } finally {
            copy.parentFile?.deleteRecursively()
        }
    }

    /** A new directory for a file that has to be plain for a moment. Each is deleted by who asked for it. */
    private fun plain(): File = File(session.dir, "plain/" + java.util.UUID.randomUUID()).apply { mkdirs() }

    /**
     * What failed is still in the SDK's send queue, the file with it: the queue is told to try again. Its item's body
     * is a caption at most, never something to send as a text of its own.
     */
    override fun retry(messageID: String): String {
        val (room, id) = parts(messageID)
        posting(room) { gateway().retry(room, id) }
        return messageID
    }

    override fun fetch(messageID: String): String {
        val (room, event) = parts(messageID)
        val file = checkNotNull(item(room, event).file) { context.getString(R.string.matrix_message_gone) }
        kept.find(messageID, file.source)?.let { return it.path }
        val directory = plain()
        try {
            val into = File(directory, "download")
            gateway().download(file.source, file.mime, into)
            val sealed = checkNotNull(kept.keep(messageID, file.source, into)) { context.getString(R.string.matrix_message_gone) }
            kept.trim(MAX_MEDIA_BYTES)
            return sealed.path
        } finally {
            directory.deleteRecursively()
        }
    }

    override fun cancel(messageID: String) {}
    override fun touch(messageIDs: List<String>) = kept.touch(messageIDs)

    override fun search(query: String): List<Person> = gateway().searchUsers(query)

    override fun startChat(personID: String): String = gateway().direct(personID)

    override fun createGroup(name: String, personIDs: List<String>): String {
        val gateway = gateway()
        return try {
            gateway.group(name, personIDs)
        } catch (e: Exception) {
            // The server may have made it before the answer was lost.
            throw IllegalStateException(GROUP_MAYBE_CREATED + (e.message ?: ""), e)
        }
    }

    override fun typing(chatID: String, on: Boolean) {
        if (showsTyping()) gateway().typing(chatID, on)
    }

    /** Makes the client anew, for a choice it takes only as it is built. */
    fun restart() {
        session.drop()
        connect()
    }

    override fun markRead(chatID: String) {
        news.remove(chatID)
        gateway().markRead(chatID, private = !publicReceipts())
    }

    override fun acceptRequest(chatID: String) {
        gateway().accept(chatID)
        refresh()
    }

    override fun deleteRequest(chatID: String) {
        gateway().reject(chatID)
        refresh()
    }

    override fun state(): SourceState = when {
        connector.unreached -> SourceState(stopped = Halts.MATRIX_UNREACHED, reconnectable = true)
        else -> SourceState(stopped = session.stoppedReason())
    }
    override fun canStartChat() = session.loggedIn

    /** The owner's tap: the answer, good or bad, is theirs to see. */
    override fun reconnect() = connector.attempt()

    /** A kept login counts before it was gone on with: offering to sign in then would replace it. */
    override fun loggedIn() = session.kept && session.stoppedReason().isEmpty()

    override fun close() {
        session.unlisten(heard)
        connector.close()
        worker.shutdown()
        session.close()
    }

    private fun keyChanged(roomID: String, userID: String) {
        val name = gateway().items(roomID).lastOrNull { it.senderID == userID }?.senderName ?: userID
        synchronized(notices) {
            val all = readNotices()
            // Once until they write or are told apart again: the SDK says it on every sync.
            val last = (0 until all.length()).map(all::getJSONObject).lastOrNull { it.getString("chat") == roomID && it.getString("user") == userID }
            val since = gateway().items(roomID).lastOrNull()?.timestampMS ?: 0
            if (last != null && last.getLong("at") > since) return
            all.put(JSONObject().put("chat", roomID).put("user", userID).put("name", name).put("at", System.currentTimeMillis()))
            session.dir.mkdirs()
            Vault.write(context, notices) { it.write(all.toString().toByteArray()) }
        }
        announce("message", roomID, "")
    }

    private fun readNotices(): JSONArray =
        if (!notices.isFile) JSONArray() else JSONArray(Vault.open(context, notices).stream().use { it.readBytes() }.toString(Charsets.UTF_8))

    /** [messageID] is the line that said the identity is new: the one it speaks of is taken as theirs. */
    override fun acceptIdentity(messageID: String) {
        val (room, event) = parts(messageID)
        val all = synchronized(notices) { readNotices() }
        val line = (0 until all.length()).map(all::getJSONObject)
            .first { it.getString("chat") == room && "key-changed:" + it.getLong("at") == event }
        gateway().acceptIdentity(line.getString("user"))
    }

    private fun notices(roomID: String): List<Message> = synchronized(notices) {
        val all = readNotices()
        (0 until all.length()).map(all::getJSONObject).filter { it.getString("chat") == roomID }.map {
            Message(
                id(roomID, "key-changed:" + it.getLong("at")), "",
                context.getString(R.string.matrix_identity_changed, it.getString("name")),
                "sent", it.getLong("at"), false, notice = "key-changed",
            )
        }
    }

    private companion object {
        const val PAGE = 50
        const val MAX_MEDIA_BYTES = 1L shl 30
    }
}
