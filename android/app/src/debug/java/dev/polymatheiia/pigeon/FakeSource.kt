package dev.polymatheiia.pigeon

import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A second network with scripted contents, for tests. Debug builds only. */
class FakeSource(override val network: String = "fake", override val label: String = "Fake") : Source, Searchable, Schedulable {
    override val searches get() = this
    override val schedules get() = this

    var emit: (String) -> Unit = {}

    var chatsError: String? = null
    var sendError: String? = null
    var sendStatus = "sent"

    /** Makes fetch, retry, search, startChat or createGroup fail with this message. */
    var fetchError: String? = null

    /** Messages whose file fetch asks for the owner's yes first, and the yeses given. */
    val needsApproval = mutableSetOf<String>()
    val approved = mutableListOf<String>()
    var retryError: String? = null
    var searchError: String? = null
    var startError: String? = null
    var groupError: String? = null

    /** While set, a fetch waits for it to open, or for a cancel of its message. */
    var fetchGate: CountDownLatch? = null

    /** While set, a sendFile waits for it to open. */
    var sendGate: CountDownLatch? = null

    /** Makes retry keep the message's ID, which the engine does not. */
    var retryKeepsID = false

    /** While set, a retry waits for it to open. */
    var retryGate: CountDownLatch? = null

    /** What fetch reports as progress events, as done to total, before it ends. */
    var fetchProgress = listOf<Pair<Long, Long>>()

    /** Who a search finds. */
    var people = listOf<Person>()
    /** What the network is said to be doing: stopped, waiting or connected. */
    @Volatile var currentState = SourceState()
    override var voice = VoiceFormat.M4A
    override var groupNotice = "not end-to-end encrypted"
    override var maxFileBytes = 100_000_000L

    /** What happens between a send and its answer. */
    var whileSending: () -> Unit = {}

    /** What a sendFile call was given. */
    data class SentFile(
        val chatID: String,
        val path: String,
        val kind: MediaKind,
        val mime: String,
        val name: String,
        val width: Int,
        val height: Int,
        val durationMS: Long,
    )

    val sent = mutableListOf<Pair<String, String>>()
    val sentFiles = mutableListOf<SentFile>()
    val retried = mutableListOf<String>()
    val fetched = mutableListOf<String>()

    /** The fetches that are running, the most there were at once, and whether one message was fetched twice at once. */
    private val fetching = mutableSetOf<String>()
    var mostFetching = 0
        private set
    var fetchedTwiceAtOnce = false
        private set
    val cancelled = mutableListOf<String>()
    val touched = mutableListOf<String>()

    /** Every cancel call, kept even when the message is fetched again. */
    val cancelCalls = mutableListOf<String>()
    val searched = mutableListOf<String>()
    val started = mutableListOf<String>()
    val groups = mutableListOf<Pair<String, List<String>>>()
    private var files = 0
    val markedRead = mutableListOf<String>()
    val accepted = mutableListOf<String>()
    val deleted = mutableListOf<String>()

    private val entries = linkedMapOf<String, Chat>()
    private val stored = mutableMapOf<String, MutableList<Message>>()

    @Synchronized
    fun addChat(
        id: String,
        name: String,
        unread: Boolean = false,
        muted: Boolean = false,
        request: Boolean = false,
        isGroup: Boolean = false,
        archived: Boolean = false,
        phone: String = "",
        encrypted: Boolean = false,
    ) {
        entries[id] = Chat(ChatKey(network, id), name, "", 0, isGroup, unread, muted, request, archived, phone, encrypted = encrypted)
        stored.getOrPut(id) { mutableListOf() }
    }

    /** A message arriving while the app runs. */
    fun deliver(chatID: String, id: String, body: String, timestampMS: Long, notify: Boolean = true, media: Media? = null) {
        synchronized(this) {
            add(chatID, Message(id, "Carol", body, "", timestampMS, false, media))
            change(chatID) { it.copy(unread = true, lastIncomingMS = maxOf(it.lastIncomingMS, timestampMS)) }
        }
        announce("message", chatID, id, notify)
    }

    fun readElsewhere(chatID: String) {
        change(chatID) { it.copy(unread = false) }
        announce("read", chatID)
    }

    /** A message that was already there when the app started: it makes no event and no unread mark. */
    fun addStored(chatID: String, id: String, body: String, timestampMS: Long, fromMe: Boolean = false) {
        synchronized(this) {
            add(chatID, Message(id, if (fromMe) "" else "Carol", body, "", timestampMS, fromMe))
            if (!fromMe) change(chatID) { it.copy(lastIncomingMS = maxOf(it.lastIncomingMS, timestampMS)) }
        }
    }

    // Message actions.

    val reacted = mutableListOf<Pair<String, String>>()
    val unreacted = mutableListOf<Pair<String, String>>()
    val replied = mutableListOf<Pair<String, String>>()
    val edited = mutableListOf<Pair<String, String>>()
    val unsentIDs = mutableListOf<String>()

    /** Makes the next actions fail with this message. */
    var actionError: String? = null

    private fun actionNow() {
        actionError?.let { error(it) }
    }

    private fun replaceMessage(messageID: String, change: (Message) -> Message): String = synchronized(this) {
        val (chatID, list) = stored.entries.first { (_, list) -> list.any { it.id == messageID } }
        list.replaceAll { if (it.id == messageID) change(it) else it }
        chatID
    }

    override fun react(messageID: String, emoji: String) {
        actionNow()
        synchronized(this) { reacted.add(messageID to emoji) }
        val chatID = replaceMessage(messageID) { it.copy(reactions = it.reactions.filter { r -> !r.mine } + Reaction(emoji, 1, true)) }
        announce("reaction", chatID, messageID)
    }

    override fun unreact(messageID: String, emoji: String) {
        actionNow()
        synchronized(this) { unreacted.add(messageID to emoji) }
        val chatID = replaceMessage(messageID) { it.copy(reactions = it.reactions.filter { r -> !(r.mine && r.emoji == emoji) }) }
        announce("reaction", chatID, messageID)
    }

    override fun reply(messageID: String, text: String): String {
        actionNow()
        val (chatID, original) = synchronized(this) {
            replied.add(messageID to text)
            stored.entries.first { (_, list) -> list.any { it.id == messageID } }.let { it.key to it.value.first { m -> m.id == messageID } }
        }
        val id = "reply-${replied.size}"
        synchronized(this) {
            add(chatID, Message(id, "", text, "sent", System.currentTimeMillis(), true, replyTo = Quote(messageID, original.senderName, original.body)))
        }
        announce("message", chatID, id)
        return id
    }

    override fun edit(messageID: String, text: String) {
        actionNow()
        synchronized(this) { edited.add(messageID to text) }
        announce("message", replaceMessage(messageID) { it.copy(body = text, edited = true) }, messageID)
    }

    override fun unsend(messageID: String) {
        actionNow()
        synchronized(this) { unsentIDs.add(messageID) }
        announce("message", replaceMessage(messageID) { it.copy(body = "", unsent = true, reactions = emptyList(), actions = Allowed()) }, messageID)
    }

    /** Someone else reacting, as the network's source reports it. */
    fun deliverReaction(chatID: String, messageID: String, emoji: String, name: String = "Carol", notify: Boolean = true) {
        replaceMessage(messageID) { it.copy(reactions = it.reactions + Reaction(emoji, 1, false, listOf(name))) }
        emit(
            JSONObject().put("type", "reaction").put("network", network).put("chatID", chatID).put("messageID", messageID)
                .put("notify", notify).put("emoji", emoji).put("name", name).toString(),
        )
    }

    private fun add(chatID: String, message: Message) {
        val messages = stored.getValue(chatID)
        messages.add(message)
        // An engine's order: time, then ID.
        messages.sortWith(compareBy<Message> { it.timestampMS }.thenBy { it.id })
        val last = messages.last()
        change(chatID) { it.copy(preview = last.body, lastActivityMS = last.timestampMS) }
    }

    @Synchronized
    private fun change(chatID: String, edit: (Chat) -> Chat) {
        entries[chatID] = edit(entries.getValue(chatID))
    }

    private fun announce(
        type: String,
        chatID: String,
        messageID: String = "",
        notify: Boolean = false,
        status: String = "",
    ) = emit(
        JSONObject().put("type", type).put("network", network).put("chatID", chatID)
            .put("messageID", messageID).put("notify", notify).put("status", status).toString(),
    )

    /** How many times chats() was asked. */
    val chatsCalls = java.util.concurrent.atomic.AtomicInteger()

    @Synchronized
    override fun chats(): List<Chat> {
        chatsCalls.incrementAndGet()
        chatsError?.let { error(it) }
        return entries.values.toList()
    }

    /** While set, a read of messages waits for it: a load that ends when the test says so. */
    @Volatile var messagesGate: java.util.concurrent.CountDownLatch? = null

    override fun messages(chatID: String, beforeMS: Long, beforeID: String): List<Message> {
        messagesGate?.await(30, java.util.concurrent.TimeUnit.SECONDS)
        return read(chatID, beforeMS, beforeID)
    }

    @Synchronized
    private fun read(chatID: String, beforeMS: Long, beforeID: String): List<Message> {
        // Like Telegram: a cursor of another chat is an error, not an empty page.
        require(beforeID.isEmpty() || stored[chatID].orEmpty().any { it.id == beforeID }) { "Not a message of this chat" }
        return stored[chatID].orEmpty().filter {
            beforeMS <= 0 || it.timestampMS < beforeMS || (it.timestampMS == beforeMS && beforeID.isNotEmpty() && it.id < beforeID)
        }.takeLast(pageLimit)
    }

    /** The most messages one read returns, the newest of those before the cursor, as a network's page is. */
    @Volatile var pageLimit = Int.MAX_VALUE

    /** The chats the network was asked for older messages of. */
    val olderAsked = mutableListOf<String>()
    override fun loadOlder(chatID: String): Boolean {
        synchronized(this) { olderAsked.add(chatID) }
        return true
    }

    /** The chats this network already knows to have nothing older to load. */
    val historyEnded = mutableSetOf<String>()
    override fun nothingOlder(chatID: String) = chatID in historyEnded

    /** The pictures this network has, by chat: a path. Asked for only when one is on screen. */
    val pictures = mutableMapOf<String, String>()
    val pictureAsks = mutableListOf<String>()

    /** When set, asking for a picture fails with this text, as the engine's does. */
    @Volatile var pictureError: String? = null

    @Synchronized
    override fun profilePicture(chatID: String): String {
        pictureAsks.add(chatID)
        pictureError?.let { error(it) }
        return pictures[chatID].orEmpty()
    }

    override fun send(chatID: String, text: String): String {
        sendError?.let { error(it) }
        val id = synchronized(this) {
            sent.add(chatID to text)
            val id = "sent-${sent.size}"
            add(chatID, Message(id, "", text, sendStatus, System.currentTimeMillis(), true))
            id
        }
        announce("message", chatID, id)
        whileSending()
        return id
    }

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
        synchronized(this) { sentFiles.add(SentFile(chatID, path, kind, mime, name, width, height, durationMS)) }
        sendGate?.let { check(it.await(10, TimeUnit.SECONDS)) { "the upload was never released" } }
        sendError?.let { error(it) }
        val id = synchronized(this) {
            val id = "file-${++files}"
            val media = Media(kind, name, mime, File(path).length(), path, width, height, durationMS)
            add(chatID, Message(id, "", name, sendStatus, System.currentTimeMillis(), true, media))
            id
        }
        announce("message", chatID, id)
        whileSending()
        return id
    }

    override fun retry(messageID: String): String {
        synchronized(this) { retried.add(messageID) }
        retryGate?.let { check(it.await(10, TimeUnit.SECONDS)) { "the retry was never released" } }
        retryError?.let { error(it) }
        val (chatID, id) = synchronized(this) {
            val (chatID, list) = stored.entries.first { (_, list) -> list.any { it.id == messageID } }
            val id = if (retryKeepsID) messageID else "retry-${retried.size}"
            list.replaceAll { if (it.id == messageID) it.copy(id = id, status = sendStatus) else it }
            chatID to id
        }
        announce("message", chatID, messageID)
        return id
    }

    override fun fetch(messageID: String): String {
        synchronized(this) {
            fetched.add(messageID)
            cancelled.remove(messageID)
            if (!fetching.add(messageID)) fetchedTwiceAtOnce = true
            mostFetching = maxOf(mostFetching, fetching.size)
        }
        try {
            return fetchNow(messageID)
        } finally {
            synchronized(this) { fetching.remove(messageID) }
        }
    }

    private fun fetchNow(messageID: String): String {
        fetchProgress.forEach { (done, total) -> announce("progress", "", messageID, status = "$done/$total") }
        fetchGate?.let { gate ->
            while (!gate.await(10, TimeUnit.MILLISECONDS)) {
                check(synchronized(this) { messageID !in cancelled }) { "cancelled" }
            }
        }
        fetchError?.let { error(it) }
        synchronized(this) { if (messageID in needsApproval && messageID !in approved) throw NeedsApproval("Ask me first") }
        val (chatID, path) = synchronized(this) {
            val (chatID, list) = stored.entries.first { (_, list) -> list.any { it.id == messageID } }
            var path = ""
            list.replaceAll {
                if (it.id != messageID) it else {
                    val media = it.media!!
                    path = media.path.ifEmpty { "/fake/media/$messageID" }
                    it.copy(media = media.copy(path = path))
                }
            }
            chatID to path
        }
        announce("message", chatID, messageID)
        return path
    }

    @Synchronized
    override fun approve(messageID: String) {
        approved.add(messageID)
    }

    @Synchronized
    override fun touch(messageIDs: List<String>) {
        touched.addAll(messageIDs)
    }

    @Synchronized
    override fun cancel(messageID: String) {
        cancelled.add(messageID)
        cancelCalls.add(messageID)
    }

    override fun search(query: String): List<Person> {
        synchronized(this) { searched.add(query) }
        searchError?.let { error(it) }
        return people.filter { query.isNotBlank() && it.name.contains(query.trim(), ignoreCase = true) }
    }

    override fun startChat(personID: String): String {
        synchronized(this) { started.add(personID) }
        startError?.let { error(it) }
        return synchronized(this) {
            addChat("chat-$personID", people.firstOrNull { it.id == personID }?.name ?: personID)
            "chat-$personID"
        }
    }

    override fun createGroup(name: String, personIDs: List<String>): String {
        synchronized(this) { groups.add(name to personIDs) }
        groupError?.let { error(it) }
        return synchronized(this) {
            addChat("group-${groups.size}", name, isGroup = true)
            "group-${groups.size}"
        }
    }

    @Synchronized
    override fun markRead(chatID: String) {
        markedRead.add(chatID)
        val was = synchronized(this) { entries[chatID]?.unread == true }
        change(chatID) { it.copy(unread = false) }
        // A network says so when a chat is read, as Telegram's updates do.
        if (was) announce("read", chatID)
    }

    @Synchronized
    override fun acceptRequest(chatID: String) {
        accepted.add(chatID)
        change(chatID) { it.copy(request = false) }
        announce("chat", chatID)
    }

    @Synchronized
    override fun deleteRequest(chatID: String) {
        deleted.add(chatID)
        entries.remove(chatID)
        stored.remove(chatID)
        announce("chat", chatID)
    }

    override fun state() = currentState
    override fun reconnect() {}

    // Search and scheduled messages

    /** What a search finds. */
    var hits = listOf<SearchHit>()
    var messageSearchError: String? = null
    val messageSearches = mutableListOf<String>()

    /** What the engine's search does to text: case and accents do not matter. */
    private fun fold(text: String) = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "").lowercase()

    /** Every term begins a word of the text. */
    private fun matches(terms: List<String>, text: String) = (" " + fold(text)).let { folded -> terms.all { folded.contains(" $it") } }

    @Synchronized
    override fun searchMessages(query: String): List<SearchHit> {
        messageSearches.add(query)
        messageSearchError?.let { error(it) }
        val terms = fold(query).split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (terms.isEmpty()) return emptyList()
        // What the network stores: chats by name and messages by text, requests not searched. `hits` are scripted extras.
        val stock = entries.values.filter { !it.request }.flatMap { chat ->
            val own = stored[chat.key.id].orEmpty()
            val chatHit = if (matches(terms, chat.name)) {
                listOf(SearchHit(chat.key, chat.name, chat.isGroup, "", own.lastOrNull()?.body ?: "", own.lastOrNull()?.timestampMS ?: 0, false))
            } else emptyList()
            chatHit + own.filter { matches(terms, it.body) }.map { SearchHit(chat.key, chat.name, chat.isGroup, it.id, it.body, it.timestampMS, it.fromMe) }
        }
        val scripted = hits.filter { matches(terms, it.chatName) || matches(terms, it.text) }
        return (stock + scripted).distinctBy { it.key to it.messageID }
            .sortedWith(compareByDescending<SearchHit> { it.timestampMS }.thenBy { !it.isChat })
    }

    val scheduledList = mutableListOf<ScheduledMessage>()
    val scheduledSent = mutableListOf<Pair<String, String>>()
    var scheduleError: String? = null
    var runDueCalls = 0
        private set
    private var scheduledIDs = 0

    /** The network's clock for scheduled messages. */
    @Volatile var nowMS = System.currentTimeMillis()

    @Synchronized
    override fun schedule(chatID: String, text: String, atMS: Long): ScheduledMessage {
        scheduleError?.let { error(it) }
        // The engine's rules: something to send, a time to come, and a chat that takes it.
        check(text.isNotBlank()) { "there is nothing to send" }
        check(atMS > nowMS) { "that time has already passed" }
        val chat = entries[chatID] ?: error("unknown chat")
        check(!chat.request) { "a message request cannot be scheduled" }
        return ScheduledMessage(ChatKey(network, chatID), "$network-s${++scheduledIDs}", text, atMS, ScheduleState.SCHEDULED)
            .also { scheduledList.add(it) }
    }

    @Synchronized
    override fun scheduled(): List<ScheduledMessage> = scheduledList.sortedBy { it.sendAtMS }

    @Synchronized
    private fun changeScheduled(id: String, edit: (ScheduledMessage) -> ScheduledMessage) {
        val i = scheduledList.indexOfFirst { it.id == id }
        check(i >= 0) { "no such scheduled message" }
        scheduledList[i] = edit(scheduledList[i])
    }

    override fun editScheduled(id: String, text: String) {
        check(text.isNotBlank()) { "there is nothing to send" }
        changeScheduled(id) { it.copy(body = text) }
    }

    override fun moveScheduled(id: String, atMS: Long) {
        check(atMS > nowMS) { "that time has already passed" }
        changeScheduled(id) { it.copy(sendAtMS = atMS, state = ScheduleState.SCHEDULED, detail = "") }
    }

    @Synchronized
    override fun cancelScheduled(id: String) {
        check(scheduledList.removeAll { it.id == id }) { "no such scheduled message" }
    }

    @Synchronized
    override fun sendScheduledNow(id: String): String {
        val message = scheduledList.firstOrNull { it.id == id } ?: error("no such scheduled message")
        return deliverScheduled(message)
    }

    /** Sends it to its chat as any send, and forgets it. */
    private fun deliverScheduled(message: ScheduledMessage): String {
        scheduledList.remove(message)
        scheduledSent.add(message.key.id to message.body)
        sent.add(message.key.id to message.body)
        val id = "sent-${sent.size}"
        add(message.key.id, Message(id, "", message.body, "sent", System.currentTimeMillis(), true))
        announce("message", message.key.id, id)
        return id
    }

    @Synchronized
    override fun runDue() {
        runDueCalls++
        for (message in scheduledList.filter { it.state == ScheduleState.SCHEDULED && it.sendAtMS <= nowMS }) {
            runCatching { deliverScheduled(message) }
        }
    }

    /** What waits for the owner, until told about. */
    val notices = mutableListOf<ScheduledMessage>()
    val noticed = mutableListOf<String>()

    @Synchronized
    override fun scheduledNotices(): List<ScheduledMessage> = notices.filter { it.id !in noticed }

    @Synchronized
    override fun scheduledNoticed(id: String) {
        noticed.add(id)
    }

    @Volatile var nextDue = 0L

    /** A test may script it; otherwise the soonest scheduled message that waits for its time. */
    @Synchronized
    override fun nextDueMS() = nextDue.takeIf { it != 0L } ?: scheduledList.filter { it.state == ScheduleState.SCHEDULED }.minOfOrNull { it.sendAtMS } ?: 0
}
