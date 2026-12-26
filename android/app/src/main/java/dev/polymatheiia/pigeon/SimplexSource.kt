package dev.polymatheiia.pigeon

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

private const val PAGE = 50
private const val SEARCH_HITS = 20
private const val KEPT_ITEMS = 500

/**
 * SimpleX as a [Source]: one for each account. The chat list is kept in memory from what the core said at the start
 * and from its events, so [chats] and [state] never wait for it. Messages are read from the core's database a page at
 * a time: there is nothing older anywhere else. Events come on the session's thread.
 */
class SimplexSource(
    val session: SimplexSession,
    private val context: Context,
    private val link: (chatID: String, isGroup: Boolean) -> Unit = { _, _ -> },
) : Source, Searchable {
    override val network = session.slot
    override val label: String get() = Accounts.label(network) { session.state.name }
    override val groupNotice = ""
    override val maxFileBytes = 1L shl 30

    /** Where this source's events go. */
    @Volatile var emit: (SourceEvent) -> Unit = {}

    private val words = SxWords(
        context.getString(R.string.sx_unsupported),
        context.getString(R.string.sx_code_changed),
        context.getString(R.string.sx_timer_off),
        context.getString(R.string.sx_invited),
    )

    private val lock = Any()
    private val known = HashMap<String, SxChat>()
    private val linked = HashSet<String>()

    /** The items lately seen, by message ID: what an action on a message needs to know of it. */
    private val items = object : LinkedHashMap<String, JSONObject>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, JSONObject>?) = size > KEPT_ITEMS
    }

    private val onState: (SxState) -> Unit = { state ->
        if (state.phase == SxPhase.READY || state.phase == SxPhase.RESTORED) runCatching { load() }
    }

    init {
        session.onEvent(::handle)
        session.listen(onState)
    }

    private fun load() {
        val filters = JSONObject().put("type", "filters").put("favorite", false).put("unread", false)
        val answer = session.send("/_get chats ${session.userID} pcc=on $filters")
        val list = answer.getJSONArray("chats")
        synchronized(lock) {
            known.clear()
            for (i in 0 until list.length()) {
                val entry = list.getJSONObject(i)
                val info = entry.getJSONObject("chatInfo")
                var chat = sxChat(info, requestAsBefore(info)) ?: continue
                val last = entry.optJSONArray("chatItems")?.let { if (it.length() > 0) it.getJSONObject(it.length() - 1) else null }
                    ?.takeUnless(::over)
                if (last != null) chat = withLast(chat, last) else chat = chat.copy(lastMS = changedAt(info))
                val stats = entry.optJSONObject("chatStats")
                chat = chat.copy(unread = (stats?.optInt("unreadCount") ?: 0) > 0 || stats?.optBoolean("unreadChat") == true)
                known[chat.id] = chat
            }
        }
        linkAll()
        announce("chat", "")
    }

    /** A contact with a request and no connection yet is one that waits for the owner, as the list says. */
    private fun requestAsBefore(info: JSONObject): SxChat? {
        val id = sxChatID(info) ?: return null
        val contact = info.optJSONObject("contact") ?: return known[id]
        val waits = contact.has("contactRequestId") && !contact.has("activeConn")
        return known[id] ?: SxChat(id, "", false, request = waits)
    }

    private fun changedAt(info: JSONObject): Long {
        val owner = info.optJSONObject("contact") ?: info.optJSONObject("groupInfo") ?: info.optJSONObject("contactRequest")
        return sxTime(owner?.optString("chatTs").orEmpty().ifEmpty { owner?.optString("updatedAt").orEmpty() })
    }

    /** The chat with what its newest item says. An item that is not shown changes nothing. */
    private fun withLast(chat: SxChat, item: JSONObject): SxChat {
        val message = sxMessage(chat.id, item, chat.name, words) ?: return chat
        val preview = when {
            message.unsent -> context.getString(R.string.sx_deleted)
            message.call != null -> CallLines.label(message.call, message.fromMe)
            message.body.isNotEmpty() -> message.body
            else -> message.media?.let { if (it.kind == MediaKind.FILE) it.name else context.getString(mediaWord(it.kind)) }.orEmpty()
        }
        return chat.copy(
            preview = preview,
            lastMS = maxOf(chat.lastMS, message.timestampMS),
            lastIncomingMS = if (sxIncoming(item)) message.timestampMS else chat.lastIncomingMS,
        )
    }

    private fun mediaWord(kind: MediaKind) = when (kind) {
        MediaKind.PHOTO -> R.string.desc_photo
        MediaKind.VIDEO -> R.string.notify_video
        MediaKind.VOICE -> R.string.notify_voice_message
        else -> R.string.notify_audio
    }

    /** A disappearing message whose time ran out while it lay in the backup, which a core that only reads keeps. */
    private fun over(item: JSONObject): Boolean {
        if (session.state.phase != SxPhase.RESTORED) return false
        val until = item.optJSONObject("meta")?.optJSONObject("itemTimed")?.optString("deleteAt").orEmpty()
        return until.isNotEmpty() && sxTime(until) < System.currentTimeMillis()
    }

    private fun linkAll() {
        val fresh = synchronized(lock) {
            known.values.filter { !it.card && !it.request && linked.add(it.id) }.map { it.id to it.isGroup }
        }
        for ((id, group) in fresh) runCatching { link(id, group) }
    }

    override fun chats(): List<Chat> = synchronized(lock) { known.values.filter { !it.card }.map(::shown) }

    private fun shown(chat: SxChat) = Chat(
        ChatKey(network, chat.id), chat.name, chat.preview, chat.lastMS, chat.isGroup, chat.unread && !chat.request,
        chat.muted, chat.request, lastIncomingMS = chat.lastIncomingMS, encrypted = true,
    )

    override fun state() = SourceState(stopped = session.state.stopped)
    override fun canStartChat() = session.state.phase == SxPhase.READY
    override fun reconnect() = session.startAgain()
    override fun startAgain() = session.startAgain()
    override fun loggedIn() = session.state.phase != SxPhase.NEEDS_PROFILE

    override fun close() = session.close()

    // Events, on the session's thread.

    private fun handle(event: JSONObject) {
        when (val type = event.optString("type")) {
            "newChatItems" -> each(event.optJSONArray("chatItems")) { arrived(it) }
            "chatItemsStatusesUpdated" -> each(event.optJSONArray("chatItems")) { entry ->
                val (chat, item) = noted(entry) ?: return@each
                val id = messageID(chat, item)
                val status = sxMessage(chat, item, "", words)?.status.orEmpty()
                if (status.isNotEmpty()) announce("send_status", chat, id, status = status)
            }
            "chatItemUpdated" -> event.optJSONObject("chatItem")?.let(::updated)
            "chatItemsDeleted" -> deleted(event)
            "chatItemReaction" -> reacted(event)
            "groupChatItemsDeleted" -> removedInGroup(event)
            "receivedContactRequest" -> requested(event)
            "rcvFileComplete", "rcvFileError", "rcvFileWarning", "rcvFileProgressXFTP", "rcvFileSndCancelled",
            "sndFileCompleteXFTP", "sndFileError", "rcvFileStart", "rcvFileAccepted",
            -> files.event(type, event)
            else -> changedChat(type, event)
        }
    }

    private fun each(list: JSONArray?, what: (JSONObject) -> Unit) {
        for (i in 0 until (list?.length() ?: 0)) runCatching { what(list!!.getJSONObject(i)) }
    }

    /** Takes in the chat and the item of an AChatItem; null for a chat that is not one here. */
    private fun noted(entry: JSONObject): Pair<String, JSONObject>? {
        val info = entry.optJSONObject("chatInfo") ?: return null
        val item = entry.optJSONObject("chatItem") ?: return null
        val id = sxChatID(info) ?: return null
        synchronized(lock) {
            sxChat(info, known[id])?.let { known[id] = it }
            items[messageID(id, item)] = item
        }
        return id to item
    }

    private fun messageID(chat: String, item: JSONObject) = "$chat/${sxItemID(item)}"

    private fun arrived(entry: JSONObject) {
        val (id, item) = noted(entry) ?: return
        val incoming = sxIncoming(item) || item.optJSONObject("content")?.optString("type") == "rcvCall"
        val fresh = item.optJSONObject("meta")?.optJSONObject("itemStatus")?.optString("type") == "rcvNew"
        var request = false
        synchronized(lock) {
            val chat = known[id] ?: return
            request = chat.request
            var next = withLast(chat, item)
            if (incoming && fresh) next = next.copy(unread = true)
            known[id] = next
        }
        linkAll()
        announce("message", id, messageID(id, item), notify = (incoming && fresh || sxCodeChanged(item)) && !request)
        files.autoReceive(item)
    }

    private fun updated(entry: JSONObject) {
        val (id, item) = noted(entry) ?: return
        files.updated(item)
        synchronized(lock) {
            val chat = known[id] ?: return@synchronized
            // Only the newest item is what the list shows.
            if (sxTime(item.optJSONObject("meta")?.optString("itemTs").orEmpty()) >= chat.lastMS) known[id] = withLast(chat, item)
        }
        announce("message", id, messageID(id, item))
    }

    private fun deleted(event: JSONObject) {
        val gone = LinkedHashMap<String, MutableList<String>>()
        each(event.optJSONArray("chatItemDeletions")) { deletion ->
            val entry = deletion.optJSONObject("toChatItem") ?: deletion.getJSONObject("deletedChatItem")
            val id = sxChatID(entry.getJSONObject("chatInfo")) ?: return@each
            val item = entry.getJSONObject("chatItem")
            synchronized(lock) {
                // A line that stays in its place, or nothing at all.
                if (deletion.has("toChatItem")) items[messageID(id, item)] = item else items.remove(messageID(id, item))
            }
            gone.getOrPut(id) { mutableListOf() } += messageID(id, item)
        }
        for ((id, messages) in gone) {
            runCatching { refreshLast(id) }
            files.forget(messages)
            messages.forEach { announce("message", id, it) }
        }
    }

    /** A member's messages went with them: only their numbers are told. */
    private fun removedInGroup(event: JSONObject) {
        changedChat("groupChatItemsDeleted", event)
        val id = sxChatID(JSONObject().put("type", "group").put("groupInfo", event.optJSONObject("groupInfo"))) ?: return
        val numbers = event.optJSONArray("chatItemIDs") ?: return
        val messages = (0 until numbers.length()).map { "$id/${numbers.getLong(it)}" }
        synchronized(lock) { messages.forEach(items::remove) }
        runCatching { refreshLast(id) }
        files.forget(messages)
        messages.forEach { announce("message", id, it) }
    }

    /** Reads what the newest item of a chat is now. */
    private fun refreshLast(id: String) {
        val page = session.send("/_get chat $id count=1").getJSONObject("chat").getJSONArray("chatItems")
        synchronized(lock) {
            val chat = known[id] ?: return
            val cleared = chat.copy(preview = "")
            known[id] = if (page.length() == 0) cleared else withLast(cleared, page.getJSONObject(page.length() - 1))
        }
    }

    private fun reacted(event: JSONObject) {
        val outer = event.optJSONObject("reaction") ?: return
        val reaction = outer.optJSONObject("chatReaction") ?: return
        val info = outer.optJSONObject("chatInfo") ?: return
        val item = reaction.optJSONObject("chatItem") ?: return
        val (id, noted) = noted(JSONObject().put("chatInfo", info).put("chatItem", item)) ?: return
        val who = reaction.optJSONObject("chatDir")
        val theirs = who?.optString("type").orEmpty().endsWith("Rcv")
        val own = noted.optJSONObject("chatDir")?.optString("type").orEmpty().endsWith("Snd")
        val name = who?.optJSONObject("groupMember")?.let(::sxMemberName) ?: synchronized(lock) { known[id]?.name.orEmpty() }
        val notify = event.optBoolean("added") && theirs && own
        announce(
            "reaction", id, messageID(id, noted), notify = notify,
            emoji = if (notify) reaction.optJSONObject("reaction")?.optString("emoji").orEmpty() else "",
            name = if (notify) name else "",
        )
    }

    private fun requested(event: JSONObject) {
        val request = event.optJSONObject("contactRequest") ?: return
        val info = event.optJSONObject("chat_")?.optJSONObject("chatInfo")
            ?: JSONObject().put("type", "contactRequest").put("contactRequest", request)
        val id = sxChatID(info) ?: return
        synchronized(lock) {
            val chat = sxChat(info, known[id]) ?: return
            known[id] = chat.copy(request = true, requestID = request.optLong("contactRequestId"), lastMS = maxOf(chat.lastMS, System.currentTimeMillis()))
        }
        announce("chat", id)
    }

    /** Events that carry a contact, a group or a chat as it is now. */
    private fun changedChat(type: String, event: JSONObject) {
        val info = event.optJSONObject("chatInfo")
            ?: (event.optJSONObject("toContact") ?: event.optJSONObject("contact"))?.let { JSONObject().put("type", "direct").put("contact", it) }
                .takeUnless { event.has("groupInfo") || event.has("toGroup") }
            ?: (event.optJSONObject("toGroup") ?: event.optJSONObject("groupInfo"))?.let { JSONObject().put("type", "group").put("groupInfo", it) }
            ?: return
        val id = sxChatID(info) ?: return
        synchronized(lock) {
            var chat = sxChat(info, known[id] ?: SxChat(id, "", id.startsWith("#"), lastMS = System.currentTimeMillis())) ?: return
            if (type == "contactConnected") chat = chat.copy(request = false)
            if (type == "contactDeletedByContact" || type == "contactDeleted") chat = chat.copy(closedWhy = "This contact was deleted.")
            known[id] = chat
        }
        linkAll()
        announce("chat", id)
    }

    private fun announce(
        type: String,
        chatID: String,
        messageID: String = "",
        status: String = "",
        notify: Boolean = false,
        emoji: String = "",
        name: String = "",
    ) {
        runCatching { emit(SourceEvent(type, ChatKey(network, chatID), messageID, notify, status, emoji, name)) }
    }

    // What the screens ask.

    private fun chatOf(id: String): SxChat = synchronized(lock) { known[id] } ?: throw IllegalArgumentException("Not a SimpleX chat")

    /** The chat, if something can be written or changed in it now. */
    private fun writable(id: String): SxChat {
        if (session.state.stopped.isNotEmpty()) throw IllegalStateException("SimpleX stopped. See Accounts.")
        val chat = chatOf(id)
        if (chat.request) throw IllegalStateException("Accept the request before replying")
        if (chat.closedWhy.isNotEmpty()) throw IllegalStateException(chat.closedWhy)
        return chat
    }

    private fun parts(messageID: String): Pair<String, Long> {
        val at = messageID.lastIndexOf('/')
        val number = messageID.substring(at + 1).toLongOrNull()
        require(at > 0 && number != null) { "Not a SimpleX message" }
        return messageID.substring(0, at) to number
    }

    /** The item of a message, from what was seen or else from the core. */
    private fun itemOf(messageID: String): JSONObject {
        synchronized(lock) { items[messageID] }?.let { return it }
        val (chat, number) = parts(messageID)
        val page = session.send("/_get chat $chat around=$number count=1").getJSONObject("chat").getJSONArray("chatItems")
        val found = (0 until page.length()).map(page::getJSONObject).firstOrNull { sxItemID(it) == number }
            ?: throw IllegalStateException("That message is gone.")
        synchronized(lock) { items[messageID] = found }
        return found
    }

    override fun messages(chatID: String, beforeMS: Long, beforeID: String): List<Message> {
        // A request that has no contact yet has nothing to read.
        if (chatID.startsWith("!")) return emptyList()
        val name = chatOf(chatID).name
        val from = if (beforeID.isEmpty()) "" else "before=${parts(beforeID).second} "
        val page = session.send("/_get chat $chatID ${from}count=$PAGE").getJSONObject("chat").getJSONArray("chatItems")
        val read = (0 until page.length()).map(page::getJSONObject).filterNot(::over)
        synchronized(lock) { read.forEach { items[messageID(chatID, it)] = it } }
        return read.mapNotNull { sxMessage(chatID, it, name, words, ::keptPath) }
            .filter { beforeID.isNotEmpty() || beforeMS == 0L || it.timestampMS < beforeMS }
    }

    override fun loadOlder(chatID: String) = true
    override fun nothingOlder(chatID: String) = true

    private fun composed(content: JSONObject) = JSONObject().put("msgContent", content).put("mentions", JSONObject())

    private fun text(body: String) = JSONObject().put("type", "text").put("text", body)

    /** Sends one message and takes it in as it was made. It is pending until the core says it left. */
    private fun sendMessage(chatID: String, message: JSONObject): String {
        val answer = session.send("/_send $chatID json ${JSONArray().put(message)}")
        val entries = answer.getJSONArray("chatItems")
        each(entries) { entry ->
            val (id, item) = noted(entry) ?: return@each
            synchronized(lock) { known[id]?.let { known[id] = withLast(it, item) } }
            announce("message", id, messageID(id, item))
        }
        return messageID(chatID, entries.getJSONObject(0).getJSONObject("chatItem"))
    }

    override fun send(chatID: String, text: String): String {
        writable(chatID)
        return sendMessage(chatID, composed(text(text)))
    }

    override fun reply(messageID: String, text: String): String {
        val (chat, number) = parts(messageID)
        writable(chat)
        return sendMessage(chat, composed(text(text)).put("quotedItemId", number))
    }

    override fun edit(messageID: String, text: String) {
        val (chat, number) = parts(messageID)
        writable(chat)
        // A caption keeps what it is the caption of.
        val before = itemOf(messageID).optJSONObject("content")?.optJSONObject("msgContent")
        val content = before?.let { JSONObject(it.toString()).put("text", text) } ?: text(text)
        val answer = session.send("/_update item $chat $number json ${composed(content)}")
        answer.optJSONObject("chatItem")?.let(::updated)
    }

    override fun unsend(messageID: String) {
        val (chat, number) = parts(messageID)
        writable(chat)
        deleted(session.send("/_delete item $chat $number broadcast"))
    }

    override fun react(messageID: String, emoji: String) = reaction(messageID, emoji, "on")

    override fun unreact(messageID: String, emoji: String) = reaction(messageID, emoji, "off")

    private fun reaction(messageID: String, emoji: String, to: String) {
        val (chat, number) = parts(messageID)
        writable(chat)
        val taken = SX_EMOJI.firstOrNull { it.trimEnd('\uFE0F') == emoji.trimEnd('\uFE0F') }
            ?: throw IllegalArgumentException("SimpleX takes only its own reactions")
        val body = JSONObject().put("type", "emoji").put("emoji", taken)
        reacted(session.send("/_reaction $chat $number $to $body"))
    }

    override fun markRead(chatID: String) {
        // Nothing is written to a restored profile before it is started.
        if (session.state.phase == SxPhase.RESTORED) return
        val unread = synchronized(lock) {
            val chat = known[chatID]
            // Telling a stranger that the request was seen is not ours to do.
            if (chat == null || chat.request || !chat.unread) false else {
                known[chatID] = chat.copy(unread = false)
                true
            }
        }
        if (!unread) return
        announce("read", chatID)
        session.send("/_read chat $chatID")
    }

    override fun acceptRequest(chatID: String) {
        val chat = chatOf(chatID)
        check(chat.request) { "Not a request" }
        val answer = if (chat.isGroup) session.send("/_join $chatID") else session.send("/_accept ${chat.requestID}")
        synchronized(lock) {
            // A request with no contact yet comes back under the contact's own key.
            if (chatID.startsWith("!")) known.remove(chatID) else known[chatID]?.let { known[chatID] = it.copy(request = false) }
        }
        // A contact that was not there before is in the answer: the chat is it from now, connected or not yet.
        if (!chat.isGroup) changedChat("acceptingContactRequest", answer)
        linkAll()
        announce("chat", chatID)
    }

    override fun deleteRequest(chatID: String) {
        val chat = chatOf(chatID)
        check(chat.request) { "Not a request" }
        if (chat.isGroup) session.send("/_delete $chatID full notify=off") else session.send("/_reject ${chat.requestID}")
        synchronized(lock) { known.remove(chatID) }
        announce("chat", chatID)
    }

    override val requestDeleteNote = "The sender is not told."

    override fun search(query: String): List<Person> {
        val text = query.trim()
        if (text.isEmpty()) return emptyList()
        return synchronized(lock) {
            known.values.filter { !it.isGroup && !it.card && !it.request && it.name.contains(text, ignoreCase = true) }
                .map { Person(it.id, it.name) }.sortedBy { it.name.lowercase() }
        }
    }

    override fun startChat(personID: String): String {
        require(personID.startsWith("@")) { "Not a SimpleX contact" }
        return chatOf(personID).id
    }

    override fun createGroup(name: String, personIDs: List<String>): String =
        throw UnsupportedOperationException("SimpleX groups are not made here")

    override val searches get() = this

    override fun searchMessages(query: String): List<SearchHit> {
        val text = query.trim().replace('\n', ' ')
        if (text.isEmpty() || (session.state.phase != SxPhase.READY && session.state.phase != SxPhase.RESTORED)) return emptyList()
        val chats = synchronized(lock) { known.values.filter { !it.card && !it.request } }
        val hits = mutableListOf<SearchHit>()
        for (chat in chats) {
            if (chat.name.contains(text, ignoreCase = true)) {
                hits += SearchHit(ChatKey(network, chat.id), chat.name, chat.isGroup, "", chat.preview, chat.lastMS, false)
            }
            val page = session.send("/_get chat ${chat.id} count=$SEARCH_HITS search=$text").getJSONObject("chat").getJSONArray("chatItems")
            for (i in 0 until page.length()) {
                if (over(page.getJSONObject(i))) continue
                val message = sxMessage(chat.id, page.getJSONObject(i), chat.name, words) ?: continue
                if (message.unsent || message.notice.isNotEmpty()) continue
                hits += SearchHit(
                    ChatKey(network, chat.id), chat.name, chat.isGroup, message.id,
                    message.body.ifEmpty { message.media?.name.orEmpty() }, message.timestampMS, message.fromMe,
                )
            }
        }
        return hits.sortedByDescending { it.timestampMS }
    }

    // Security codes, disappearing messages and groups.

    /** The code both sides of a contact see alike while nobody is between them. */
    fun securityCode(chatID: String): SxCode {
        require(chatID.startsWith("@")) { "Only a contact has a security code" }
        writable(chatID)
        val answer = session.send("/_get code $chatID")
        changedChat("contactCode", answer)
        return SxCode(answer.getString("connectionCode"), chatOf(chatID).verified)
    }

    /** Marks the contact as verified with [code], which the owner compared; null takes the mark away. */
    fun setVerified(chatID: String, code: String?): Boolean {
        require(chatID.startsWith("@")) { "Only a contact has a security code" }
        writable(chatID)
        val answer = session.send("/_verify code $chatID" + code?.let { " $it" }.orEmpty())
        val verified = answer.optBoolean("verified")
        synchronized(lock) { known[chatID]?.let { known[chatID] = it.copy(verified = verified) } }
        return verified
    }

    fun timer(chatID: String): Int = chatOf(chatID).timerSeconds

    /**
     * After how long messages with the contact disappear, on both phones; 0 turns it off. It holds once the other
     * side allows it too.
     */
    fun setTimer(chatID: String, seconds: Int) {
        require(chatID.startsWith("@")) { "A group's timer is set by its owner" }
        val preferences = JSONObject(writable(chatID).preferences)
        val timed = JSONObject().put("allow", if (seconds == 0) "no" else "yes")
        if (seconds > 0) timed.put("ttl", seconds)
        changedChat("contactPrefsUpdated", session.send("/_set prefs $chatID ${preferences.put("timedMessages", timed)}"))
    }

    fun leaveGroup(chatID: String) {
        require(chatID.startsWith("#")) { "Not a group" }
        writable(chatID)
        changedChat("leftMemberUser", session.send("/_leave $chatID"))
    }

    // Files.

    private val host = object : SimplexFilesHost {
        override val session get() = this@SimplexSource.session
        override fun itemOf(messageID: String) = this@SimplexSource.itemOf(messageID)
        override fun noted(entry: JSONObject) = this@SimplexSource.noted(entry)
        override fun announce(type: String, chatID: String, messageID: String, status: String) =
            this@SimplexSource.announce(type, chatID, messageID, status = status)
    }
    private val files = SimplexFiles(context, host)

    private fun keptPath(messageID: String, file: SxFile) = files.keptPath(messageID, file)

    override fun sendFile(
        chatID: String, path: String, kind: MediaKind, mime: String, name: String, width: Int, height: Int, durationMS: Long,
    ): String {
        writable(chatID)
        val outgoing = files.prepare(path, kind, name, durationMS, maxFileBytes)
        val id = try {
            sendMessage(chatID, outgoing.message)
        } catch (e: Exception) {
            files.drop(outgoing, sent = false)
            throw e
        }
        files.sent(id, outgoing)
        return id
    }

    /** Sends the failed message's content again and takes the failed one off this phone. */
    override fun retry(messageID: String): String {
        val (chat, number) = parts(messageID)
        writable(chat)
        val item = itemOf(messageID)
        val content = item.optJSONObject("content")?.optJSONObject("msgContent")
        check(content != null && sxMessage(chat, item, "", words)?.status == "failed") { "Not a failed message" }
        val message = composed(content)
        item.optJSONObject("quotedItem")?.optLong("itemId")?.takeIf { it != 0L }?.let { message.put("quotedItemId", it) }
        val source = item.optJSONObject("file")?.optJSONObject("fileSource")?.let(files::copy)
        source?.let { message.put("fileSource", it) }
        val id = try {
            sendMessage(chat, message)
        } catch (e: Exception) {
            source?.let(files::dropCopy)
            throw e
        }
        deleted(session.send("/_delete item $chat $number internal"))
        return id
    }

    override fun fetch(messageID: String): String = files.fetch(messageID)
    override fun cancel(messageID: String) = files.cancel(messageID)
    override fun approve(messageID: String) = files.approve(messageID)
    override fun touch(messageIDs: List<String>) = files.touch(messageIDs)

    override fun profilePicture(chatID: String): String =
        synchronized(lock) { known[chatID]?.image }?.let { files.picture(chatID, it) }.orEmpty()
}
